package lh.editor

data class FoldRange(val startLine: Int, val endLine: Int)

/** Declarative folding rules of a [LanguageProfile]. Pure data, no Swing. */
data class FoldRules(
    val brackets: List<Pair<Char, Char>> = listOf('{' to '}', '[' to ']'),
    val lineComments: List<String> = emptyList(),
    val blockComment: Pair<String, String>? = null,
    val quotes: Set<Char> = setOf('"', '\''),
    /** Indentation-based folding (Python and other `end`-terminated or layout languages). */
    val indent: IndentFold? = null,
    /** Fold `<tag>`...`</tag>` pairs. */
    val xml: XmlFold? = null,
    /** Multi-line strings/comments (open to close). They fold as a unit and hide brackets and quotes inside them. */
    val multilines: List<Pair<String, String>> = emptyList(),
    /** YAML: mappings, sequences (also at the key's indentation), items, block scalars, documents and flow collections. */
    val yaml: Boolean = false,
    /** Markdown: headings (until the next heading of the same or a higher level) and fenced code blocks. */
    val markdown: Boolean = false,
    /** ini / TOML / properties: `[section]` until the next section header. */
    val sections: Boolean = false,
    /** HTTP messages: header block and body. */
    val http: Boolean = false,
    /** Unified diff: files and hunks. */
    val diff: Boolean = false,
    /** `// region` ... `// endregion`, `#region` ... `#endregion`. */
    val regions: Boolean = false,
    /** Line pairs (begin pattern, end pattern), e.g. PEM `-----BEGIN` / `-----END`. */
    val linePairs: List<Pair<Regex, Regex>> = emptyList(),
) {
    companion object { val None = FoldRules(brackets = emptyList(), quotes = emptySet()) }
}

data class IndentFold(val requireColonSuffix: Boolean = false, val commentPrefix: String = "#")

/** [voidElements] never nest (HTML); a non-empty set (or [ignoreCase]) also compares tag names case-insensitively. */
data class XmlFold(val voidElements: Set<String> = emptySet(), val ignoreCase: Boolean = voidElements.isNotEmpty(), val rawText: Set<String> = emptySet())

/** Linear-time fold computation shared by the editor and tests. Never throws on malformed input. */
object FoldingEngine {
    fun compute(lines: List<String>, rules: FoldRules): List<FoldRange> {
        val out = LinkedHashSet<FoldRange>()
        var skip: BooleanArray? = null
        if (rules.yaml) skip = yamlFolds(lines, out)
        if (rules.brackets.isNotEmpty() || rules.multilines.isNotEmpty() || rules.blockComment != null) bracketFolds(lines, rules, out, skip)
        rules.indent?.let { indentFolds(lines, it, out) }
        rules.xml?.let { xmlFolds(lines, it, out) }
        if (rules.markdown) markdownFolds(lines, out)
        if (rules.sections) sectionFolds(lines, out)
        if (rules.http) httpFolds(lines, out)
        if (rules.diff) diffFolds(lines, out)
        if (rules.regions) regionFolds(lines, out)
        for ((begin, end) in rules.linePairs) linePairFolds(lines, begin, end, out)
        return out.sortedWith(compareBy(FoldRange::startLine, FoldRange::endLine))
    }

    // ---- brackets, quotes, comments, multi-line strings ---------------------------------------------

    private fun bracketFolds(lines: List<String>, rules: FoldRules, out: MutableSet<FoldRange>, skip: BooleanArray?) {
        val openers = rules.brackets.associate { it.first to it.second }
        val closers = rules.brackets.map { it.second }.toSet()
        val stack = ArrayList<Pair<Int, Char>>() // (line, expected closer)
        val blocks = ArrayList<Pair<String, String>>()
        rules.blockComment?.let { blocks += it }
        blocks += rules.multilines
        var inBlock = -1
        var blockStart = 0
        for ((lineIndex, line) in lines.withIndex()) {
            if (skip != null && skip[lineIndex] && inBlock < 0) continue
            var quote: Char? = null
            var escaped = false
            var i = 0
            scan@ while (i < line.length) {
                val c = line[i]
                if (inBlock >= 0) {
                    val close = blocks[inBlock].second
                    val at = line.indexOf(close, i)
                    if (at < 0) break@scan
                    if (lineIndex > blockStart) out += FoldRange(blockStart, lineIndex)
                    inBlock = -1
                    i = at + close.length
                    continue
                }
                if (quote != null) {
                    if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == quote) quote = null
                    i++
                    continue
                }
                for (b in blocks.indices) {
                    if (line.startsWith(blocks[b].first, i)) {
                        inBlock = b; blockStart = lineIndex; i += blocks[b].first.length
                        continue@scan
                    }
                }
                for (lc in rules.lineComments) if (line.startsWith(lc, i)) break@scan
                when {
                    c in rules.quotes -> quote = c
                    c in openers -> stack += lineIndex to openers.getValue(c)
                    c in closers -> {
                        val at = stack.indexOfLast { it.second == c }
                        if (at >= 0) {
                            val start = stack[at].first
                            while (stack.size > at) stack.removeAt(stack.lastIndex)
                            if (lineIndex > start) out += FoldRange(start, lineIndex)
                        }
                    }
                }
                i++
            }
            // single-line strings do not continue across lines
        }
    }

    // ---- indentation (Python, Ruby, Lua, Elixir ...) -------------------------------------------------

    private fun indentWidth(line: String): Int {
        var w = 0
        for (ch in line) { if (ch == ' ') w++ else if (ch == '\t') w += 4 else break }
        return w
    }

    private fun indentFolds(lines: List<String>, cfg: IndentFold, out: MutableSet<FoldRange>) {
        val stack = ArrayList<Pair<Int, Int>>() // (line, indent)
        var lastNonBlank = -1
        fun closeWhile(predicate: (Int) -> Boolean) {
            while (stack.isNotEmpty() && predicate(stack.last().second)) {
                val (start, _) = stack.removeAt(stack.lastIndex)
                if (lastNonBlank > start) out += FoldRange(start, lastNonBlank)
            }
        }
        for ((i, line) in lines.withIndex()) {
            if (line.isBlank()) continue
            val trimmed = line.trimStart()
            if (cfg.commentPrefix.isNotEmpty() && trimmed.startsWith(cfg.commentPrefix)) continue
            val d = indentWidth(line)
            closeWhile { d <= it }
            val opener = if (cfg.requireColonSuffix) {
                trimmed.substringBefore(cfg.commentPrefix).trimEnd().endsWith(":")
            } else true
            if (opener) stack += i to d
            lastNonBlank = i
        }
        closeWhile { true }
    }

    // ---- YAML -----------------------------------------------------------------------------------------

    private val yamlBlockScalarHeader = Regex("""(?:^|\s)[|>][+-]?[0-9]?[+-]?\s*(?:#.*)?$""")

    /** Returns a per-line flag of block-scalar content lines (they hide brackets and quotes). */
    private fun yamlFolds(lines: List<String>, out: MutableSet<FoldRange>): BooleanArray {
        val scalar = BooleanArray(lines.size)
        class Open(val line: Int, val indent: Int, val keyOnly: Boolean)
        val stack = ArrayList<Open>()
        var lastContent = -1
        var docStart = -1
        var firstContent = -1
        var markersSeen = false
        fun closeDoc(end: Int) {
            if (docStart >= 0 && end > docStart) out += FoldRange(docStart, end)
        }
        fun close(predicate: (Open) -> Boolean) {
            while (stack.isNotEmpty() && predicate(stack.last())) {
                val e = stack.removeAt(stack.lastIndex)
                if (lastContent > e.line) out += FoldRange(e.line, lastContent)
            }
        }
        var scalarBase = -1
        for ((i, line) in lines.withIndex()) {
            if (scalarBase >= 0) {
                if (line.isBlank()) { continue }
                if (indentWidth(line) > scalarBase) { scalar[i] = true; lastContent = i; continue }
                scalarBase = -1
            }
            if (line.isBlank()) continue
            val trimmed = line.trimStart()
            if (trimmed.startsWith("#")) continue
            if (indentWidth(line) == 0 && ((line.startsWith("---") && (line.length == 3 || line[3].isWhitespace())) || line.trimEnd() == "...")) {
                close { true }
                if (docStart >= 0) closeDoc(lastContent)
                else if (!markersSeen && firstContent >= 0 && lastContent > firstContent) out += FoldRange(firstContent, lastContent)
                markersSeen = true
                if (line.startsWith("---")) { docStart = i; lastContent = i } else docStart = -1
                continue
            }
            if (firstContent < 0) firstContent = i
            if (trimmed[0] == ']' || trimmed[0] == '}') { val di = indentWidth(line); close { e -> e.indent > di }; lastContent = i; continue } // end of a multi-line flow collection
            val d = indentWidth(line)
            val isItem = trimmed.startsWith("- ") || trimmed == "-"
            close { e -> e.indent > d || (e.indent == d && !(e.keyOnly && isItem)) }
            val body = stripYamlComment(trimmed)
            val keyOnly = isKeyOnly(body)
            stack += Open(i, d, !isItem && keyOnly)
            if (yamlBlockScalarHeader.containsMatchIn(body)) scalarBase = d
            lastContent = i
        }
        close { true }
        closeDoc(lastContent)
        return scalar
    }

    private fun stripYamlComment(s: String): String {
        var q: Char? = null
        for (k in s.indices) {
            val c = s[k]
            if (q != null) { if (c == q) q = null; continue }
            if (c == '"' || c == '\'') { if (k == 0 || s[k - 1] == ' ' || s[k - 1] == ':' || s[k - 1] == '-') q = c; continue }
            if (c == '#' && (k == 0 || s[k - 1].isWhitespace())) return s.substring(0, k).trimEnd()
        }
        return s
    }

    /** `key:`, `key: &anchor`, `key: !!tag`, `"quoted key":` and the like: a node whose children follow on later lines. */
    private fun isKeyOnly(body: String): Boolean {
        if (!body.endsWith(":")) {
            val after = body.substringAfter(": ", "").trim()
            return after.isNotEmpty() && body.contains(": ") && (after.startsWith("&") || after.startsWith("!")) && !after.contains(' ')
        }
        return true
    }

    // ---- XML / HTML -----------------------------------------------------------------------------------

    private fun xmlFolds(lines: List<String>, cfg: XmlFold, out: MutableSet<FoldRange>) {
        val stack = ArrayList<Pair<Int, String>>()
        val fold = { s: String -> if (cfg.ignoreCase) s.lowercase() else s }
        // state: 0 text, 1 inside a tag, 2 comment, 3 CDATA, 4 processing instruction, 5 declaration, 6 raw text (script/style)
        var state = 0
        var startLine = 0
        var tagName = ""
        var closing = false
        var quote = 0.toChar()
        var depth = 0 // `[` nesting inside <!DOCTYPE ...>
        var rawEnd = ""
        for ((ln, line) in lines.withIndex()) {
            var i = 0
            val n = line.length
            while (i < n) {
                when (state) {
                    0 -> {
                        val lt = line.indexOf('<', i)
                        if (lt < 0) { i = n; continue }
                        when {
                            line.startsWith("<!--", lt) -> { state = 2; startLine = ln; i = lt + 4 }
                            line.startsWith("<![CDATA[", lt) -> { state = 3; startLine = ln; i = lt + 9 }
                            line.startsWith("<?", lt) -> { state = 4; startLine = ln; i = lt + 2 }
                            line.startsWith("<!", lt) -> { state = 5; startLine = ln; depth = 0; quote = 0.toChar(); i = lt + 2 }
                            lt + 1 < n && line[lt + 1] == '/' -> {
                                var e = lt + 2
                                while (e < n && isNameChar(line[e])) e++
                                tagName = fold(line.substring(lt + 2, e)); closing = true; startLine = ln; state = 1; quote = 0.toChar(); i = e
                            }
                            lt + 1 < n && (line[lt + 1].isLetter() || line[lt + 1] == '_') -> {
                                var e = lt + 1
                                while (e < n && isNameChar(line[e])) e++
                                tagName = fold(line.substring(lt + 1, e)); closing = false; startLine = ln; state = 1; quote = 0.toChar(); i = e
                            }
                            else -> i = lt + 1
                        }
                    }
                    1 -> {
                        val c = line[i]
                        if (quote != 0.toChar()) { if (c == quote) quote = 0.toChar(); i++; continue }
                        if (c == '"' || c == '\'') { quote = c; i++; continue }
                        if (c == '>') {
                            val selfClosing = i > 0 && line[i - 1] == '/'
                            state = 0
                            if (closing) {
                                val at = stack.indexOfLast { it.second == tagName }
                                if (at >= 0) {
                                    val start = stack[at].first
                                    while (stack.size > at) stack.removeAt(stack.lastIndex)
                                    if (ln > start) out += FoldRange(start, ln)
                                }
                            } else if (selfClosing) {
                                if (ln > startLine) out += FoldRange(startLine, ln)
                            } else if (tagName !in cfg.voidElements) {
                                stack += startLine to tagName
                                if (tagName in cfg.rawText) { state = 6; rawEnd = "</$tagName" }
                            }
                        }
                        i++
                    }
                    2 -> {
                        val e = line.indexOf("-->", i)
                        if (e < 0) { i = n } else { state = 0; if (ln > startLine) out += FoldRange(startLine, ln); i = e + 3 }
                    }
                    3 -> {
                        val e = line.indexOf("]]>", i)
                        if (e < 0) { i = n } else { state = 0; if (ln > startLine) out += FoldRange(startLine, ln); i = e + 3 }
                    }
                    4 -> {
                        val e = line.indexOf("?>", i)
                        if (e < 0) { i = n } else { state = 0; if (ln > startLine) out += FoldRange(startLine, ln); i = e + 2 }
                    }
                    5 -> {
                        val c = line[i]
                        if (quote != 0.toChar()) { if (c == quote) quote = 0.toChar() }
                        else if (c == '"' || c == '\'') quote = c
                        else if (c == '[') depth++
                        else if (c == ']') { if (depth > 0) depth-- }
                        else if (c == '>' && depth == 0) { state = 0; if (ln > startLine) out += FoldRange(startLine, ln) }
                        i++
                    }
                    else -> { // raw text up to </script>
                        val e = line.indexOf(rawEnd, i, ignoreCase = true)
                        if (e < 0) { i = n } else { state = 0; i = e }
                    }
                }
            }
        }
    }

    private fun isNameChar(c: Char) = c.isLetterOrDigit() || c == '_' || c == ':' || c == '.' || c == '-'

    // ---- Markdown ---------------------------------------------------------------------------------------

    private fun markdownFolds(lines: List<String>, out: MutableSet<FoldRange>) {
        class Heading(val line: Int, val level: Int)
        val open = ArrayList<Heading>()
        var lastContent = -1
        var fence: String? = null
        var fenceStart = -1
        for ((i, line) in lines.withIndex()) {
            val t = line.trimStart()
            val indentOk = line.length - t.length <= 3
            if (fence != null) {
                if (indentOk && t.startsWith(fence) && t.trimEnd().all { it == fence!![0] }) {
                    if (i > fenceStart) out += FoldRange(fenceStart, i)
                    fence = null; lastContent = i
                }
                continue
            }
            if (indentOk && (t.startsWith("```") || t.startsWith("~~~"))) {
                fence = t.takeWhile { it == t[0] }; fenceStart = i; lastContent = i; continue
            }
            if (line.isBlank()) continue
            val level = if (indentOk) t.takeWhile { it == '#' }.length else 0
            if (level in 1..6 && (t.length == level || t[level] == ' ' || t[level] == '\t')) {
                while (open.isNotEmpty() && open.last().level >= level) {
                    val h = open.removeAt(open.lastIndex)
                    if (lastContent > h.line) out += FoldRange(h.line, lastContent)
                }
                open += Heading(i, level)
            }
            lastContent = i
        }
        if (fence != null && lastContent > fenceStart) out += FoldRange(fenceStart, lastContent)
        for (h in open.asReversed()) if (lastContent > h.line) out += FoldRange(h.line, lastContent)
    }

    // ---- sections (ini, TOML, properties) --------------------------------------------------------------

    private fun sectionFolds(lines: List<String>, out: MutableSet<FoldRange>) {
        var start = -1
        var last = -1
        for ((i, line) in lines.withIndex()) {
            val t = line.trim()
            if (t.isEmpty()) continue
            if (t.startsWith("[") && t.endsWith("]") && !t.contains('=')) {
                if (start >= 0 && last > start) out += FoldRange(start, last)
                start = i
            }
            if (!t.startsWith("#") && !t.startsWith(";") || start < 0) last = i
        }
        if (start >= 0 && last > start) out += FoldRange(start, last)
    }

    // ---- HTTP messages ---------------------------------------------------------------------------------

    private val httpStart = Regex("""^(?:[A-Z]{3,10}\s+\S+(?:\s+HTTP/\d(?:\.\d)?)?|HTTP/\d(?:\.\d)?\s+\d{3}.*)$""")

    private fun httpFolds(lines: List<String>, out: MutableSet<FoldRange>) {
        val n = lines.size
        fun boundary(k: Int) = lines[k].startsWith("###") || (lines[k].startsWith("HTTP/") && httpStart.matches(lines[k].trimEnd()))
        var i = 0
        while (i < n) {
            if (!httpStart.matches(lines[i].trimEnd())) { i++; continue }
            val start = i
            var j = i + 1
            while (j < n && lines[j].isNotBlank()) j++ // headers end at the blank line (or the end)
            if (j - 1 > start) out += FoldRange(start, j - 1)
            var k = j + 1
            while (k < n && !boundary(k)) k++
            var end = minOf(k, n) - 1
            while (end > j && lines[end].isBlank()) end--
            if (j < n && end > j) out += FoldRange(j, end)
            i = maxOf(k, i + 1)
        }
    }

    // ---- unified diff -----------------------------------------------------------------------------------

    private fun diffFolds(lines: List<String>, out: MutableSet<FoldRange>) {
        var file = -1
        var hunk = -1
        var last = -1
        fun closeHunk() { if (hunk >= 0 && last > hunk) out += FoldRange(hunk, last); hunk = -1 }
        fun closeFile() { closeHunk(); if (file >= 0 && last > file) out += FoldRange(file, last); file = -1 }
        for ((i, line) in lines.withIndex()) {
            val fileStart = line.startsWith("diff ") || (line.startsWith("--- ") && lines.getOrNull(i + 1)?.startsWith("+++ ") == true && file < 0)
            if (fileStart) { closeFile(); file = i }
            else if (line.startsWith("@@")) { closeHunk(); hunk = i }
            if (line.isNotEmpty()) last = i
        }
        closeFile()
    }

    // ---- region markers ----------------------------------------------------------------------------------

    private val regionStart = Regex("""^\s*(?://|#|--|;|/\*)\s*#?region\b.*""", RegexOption.IGNORE_CASE)
    private val regionEnd = Regex("""^\s*(?://|#|--|;|/\*)\s*#?end\s*region\b.*""", RegexOption.IGNORE_CASE)

    private fun regionFolds(lines: List<String>, out: MutableSet<FoldRange>) {
        val stack = ArrayList<Int>()
        for ((i, line) in lines.withIndex()) {
            if (line.length > 400) continue
            when {
                regionEnd.matches(line) -> if (stack.isNotEmpty()) { val s = stack.removeAt(stack.lastIndex); if (i > s) out += FoldRange(s, i) }
                regionStart.matches(line) -> stack += i
            }
        }
    }

    private fun linePairFolds(lines: List<String>, begin: Regex, end: Regex, out: MutableSet<FoldRange>) {
        var start = -1
        for ((i, line) in lines.withIndex()) {
            if (line.length > 400) continue
            if (start < 0) { if (begin.containsMatchIn(line)) start = i }
            else if (end.containsMatchIn(line)) { if (i > start) out += FoldRange(start, i); start = -1 }
        }
    }
}
