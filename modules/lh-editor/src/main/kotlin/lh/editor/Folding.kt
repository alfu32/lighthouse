package lh.editor

data class FoldRange(val startLine: Int, val endLine: Int)

/** Declarative folding rules of a [LanguageProfile]. Pure data, no Swing. */
data class FoldRules(
    val brackets: List<Pair<Char, Char>> = listOf('{' to '}', '[' to ']'),
    val lineComments: List<String> = emptyList(),
    val blockComment: Pair<String, String>? = null,
    val quotes: Set<Char> = setOf('"', '\''),
    /** Indentation-based folding (YAML, Python). */
    val indent: IndentFold? = null,
    /** Fold `<tag>`...`</tag>` pairs. */
    val xml: XmlFold? = null,
) {
    companion object { val None = FoldRules(brackets = emptyList(), quotes = emptySet()) }
}

data class IndentFold(val requireColonSuffix: Boolean = false, val commentPrefix: String = "#")
data class XmlFold(val voidElements: Set<String> = emptySet())

/** Linear-time fold computation shared by the editor and tests. */
object FoldingEngine {
    fun compute(lines: List<String>, rules: FoldRules): List<FoldRange> {
        val out = LinkedHashSet<FoldRange>()
        if (rules.brackets.isNotEmpty()) bracketFolds(lines, rules, out)
        rules.indent?.let { indentFolds(lines, it, out) }
        rules.xml?.let { xmlFolds(lines, it, out) }
        return out.sortedWith(compareBy(FoldRange::startLine, FoldRange::endLine))
    }

    private fun bracketFolds(lines: List<String>, rules: FoldRules, out: MutableSet<FoldRange>) {
        val openers = rules.brackets.associate { it.first to it.second }
        val closers = rules.brackets.map { it.second }.toSet()
        val stack = ArrayList<Pair<Int, Char>>() // (line, expected closer)
        val block = rules.blockComment
        var inBlock = false
        for ((lineIndex, line) in lines.withIndex()) {
            var quote: Char? = null
            var escaped = false
            var i = 0
            scan@ while (i < line.length) {
                val c = line[i]
                if (inBlock) {
                    if (line.startsWith(block!!.second, i)) { inBlock = false; i += block.second.length } else i++
                    continue
                }
                if (quote != null) {
                    if (escaped) escaped = false else if (c == '\\') escaped = true else if (c == quote) quote = null
                    i++
                    continue
                }
                if (block != null && line.startsWith(block.first, i)) { inBlock = true; i += block.first.length; continue }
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

    private val tagPattern = Regex("""<(/?)([A-Za-z][\w:.-]*)((?:"[^"]*"|'[^']*'|[^>"'])*?)(/?)>""")

    private fun xmlFolds(lines: List<String>, cfg: XmlFold, out: MutableSet<FoldRange>) {
        val stack = ArrayList<Pair<Int, String>>()
        var commentStart = -1
        for ((lineIndex, line) in lines.withIndex()) {
            var text = line
            if (commentStart >= 0) {
                val end = text.indexOf("-->")
                if (end < 0) continue
                if (lineIndex > commentStart) out += FoldRange(commentStart, lineIndex)
                commentStart = -1
                text = text.substring(end + 3)
            }
            // strip complete single-line comments, detect an opening multi-line comment
            while (true) {
                val s = text.indexOf("<!--")
                if (s < 0) break
                val e = text.indexOf("-->", s + 4)
                if (e < 0) { commentStart = lineIndex; text = text.substring(0, s); break }
                text = text.removeRange(s, e + 3)
            }
            for (m in tagPattern.findAll(text)) {
                val closing = m.groupValues[1].isNotEmpty()
                val name = m.groupValues[2].lowercase()
                val selfClosing = m.groupValues[4].isNotEmpty()
                if (selfClosing || (!closing && name in cfg.voidElements)) continue
                if (!closing) stack += lineIndex to name
                else {
                    val at = stack.indexOfLast { it.second == name }
                    if (at >= 0) {
                        val start = stack[at].first
                        while (stack.size > at) stack.removeAt(stack.lastIndex)
                        if (lineIndex > start) out += FoldRange(start, lineIndex)
                    }
                }
            }
        }
    }
}
