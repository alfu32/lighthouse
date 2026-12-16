package lh.editor

import java.awt.Color

data class SyntaxToken(val start: Int, val endExclusive: Int, val color: Color)

data class SyntaxColorPalette(
    val default: Color,
    val keyword: Color,
    val comment: Color,
    val stringLiteral: Color,
    val numberLiteral: Color,
    val variable: Color,
    val variableUnresolved: Color,
    val functionSymbol: Color,
    val typeSymbol: Color,
    val valueSymbol: Color,
    val property: Color,
    val tag: Color,
    val attribute: Color,
    /** `{{secret}}` variables (value masked in the hover). */
    val variableSecret: Color = Color(0xe5c07b),
    /** `{{$guid}}`, `{{$timestamp}}`... generated per request. */
    val variableDynamic: Color = Color(0x8b9bb4),
    /** External sources: `{{kp:...}}`, `{{process.env.X}}`, `.env`. */
    val variableExternal: Color = Color(0x6fb3b8),
    /** Added / removed lines of a diff. */
    val inserted: Color = Color(0x4ec27a),
    val deleted: Color = Color(0xf48771),
) {
    /** Colour of a `{{variable}}` reference in resolution state [state]. */
    fun variableColor(state: VariableState): Color = when (state) {
        VariableState.Unresolved -> variableUnresolved
        VariableState.Secret -> variableSecret
        VariableState.Dynamic -> variableDynamic
        VariableState.External -> variableExternal
        else -> variable
    }

    fun color(role: TokenRole): Color = when (role) {
        TokenRole.Keyword -> keyword
        TokenRole.Property -> property
        TokenRole.Tag -> tag
        TokenRole.Attribute -> attribute
        TokenRole.Type -> typeSymbol
        TokenRole.Function -> functionSymbol
        TokenRole.Value -> valueSymbol
        TokenRole.String -> stringLiteral
        TokenRole.Number -> numberLiteral
        TokenRole.Comment -> comment
        TokenRole.Variable -> variable
        TokenRole.Inserted -> inserted
        TokenRole.Deleted -> deleted
    }
}

/** Tokens of one line plus the scanner state at the end of it (for lines that continue a comment, string, block scalar, fence or HTTP body). */
data class LineHighlight(val tokens: List<SyntaxToken>, val endState: Int)

/**
 * Per-line tokenizer driven by [LanguageProfile]s. Pure logic: safe to call headless.
 *
 * Multi-line constructs (block comments, triple-quoted/template strings, CDATA, YAML block scalars, Markdown fences and the
 * body of an HTTP message) are carried from line to line as a small integer state: the state at the start of a line is the
 * end state of the previous one ([endState] is the cheap way to compute it). State 0 is "normal". Encoding: 1 block comment,
 * 2..39 multi-line string number n-2, 40/41 fence, 100+indent YAML block scalar, 1000+n HTTP headers (body language n),
 * 2000+1000*n+inner HTTP body in language n whose own state is inner.
 */
object RegexSyntaxHighlighter {
    val DarkPalette = SyntaxColorPalette(
        default = Color(0xd4d4d4), keyword = Color(0xcc7832), comment = Color(0x6a9955),
        stringLiteral = Color(0xce9178), numberLiteral = Color(0xb5cea8),
        variable = Color(0xc586c0), variableUnresolved = Color(0xf48771),
        functionSymbol = Color(0xdcdcaa), typeSymbol = Color(0x4ec9b0), valueSymbol = Color(0x9cdcfe),
        property = Color(0x9cdcfe), tag = Color(0x569cd6), attribute = Color(0x9cdcfe),
        variableSecret = Color(0xe5c07b), variableDynamic = Color(0x8b9bb4), variableExternal = Color(0x6fb3b8),
        inserted = Color(0x4ec27a), deleted = Color(0xf48771),
    )
    val LightPalette = SyntaxColorPalette(
        default = Color(0x24292f), keyword = Color(0x8250df), comment = Color(0x6a737d),
        stringLiteral = Color(0xa31515), numberLiteral = Color(0x0550ae),
        variable = Color(0x953800), variableUnresolved = Color(0xcf222e),
        functionSymbol = Color(0x6f42c1), typeSymbol = Color(0x007c83), valueSymbol = Color(0x005cc5),
        property = Color(0x0550ae), tag = Color(0x116329), attribute = Color(0x953800),
        variableSecret = Color(0x7d6608), variableDynamic = Color(0x6e7781), variableExternal = Color(0x0b6e75),
        inserted = Color(0x1a7f37), deleted = Color(0xcf222e),
    )

    internal val numberPattern = Regex("""\b(?:0[xX][0-9a-fA-F_]+|0[bB][01_]+|\d[\d_]*(?:\.\d+)?(?:[eE][+-]?\d+)?[fFlLuUdD]?)\b""")

    fun normalizeLanguage(languageId: String): String = LanguageProfiles.normalize(languageId)

    /** True when lines of [languageId] can start in a non-zero state (so a host has to track [endState]). */
    fun isStateful(languageId: String): Boolean = LanguageProfiles.get(languageId).stateful

    fun highlightLine(
        languageId: String,
        line: String,
        declarationSymbols: List<DeclarationSymbol> = emptyList(),
        semanticIdentifierColors: Map<String, Color> = emptyMap(),
        palette: SyntaxColorPalette = DarkPalette,
        variableHook: VariableHook? = VariableHook.Default,
        startState: Int = 0,
    ): List<SyntaxToken> =
        highlightWithState(languageId, line, startState, declarationSymbols, semanticIdentifierColors, palette, variableHook).tokens

    fun highlightWithState(
        languageId: String,
        line: String,
        startState: Int,
        declarationSymbols: List<DeclarationSymbol> = emptyList(),
        semanticIdentifierColors: Map<String, Color> = emptyMap(),
        palette: SyntaxColorPalette = DarkPalette,
        variableHook: VariableHook? = VariableHook.Default,
    ): LineHighlight {
        val profile = LanguageProfiles.get(languageId)
        if (line.isEmpty()) return LineHighlight(emptyList(), emptyLineState(profile, startState))
        val pass = LinePass(profile, line, palette, false, variableHook)
        val end = pass.run(startState)
        val occupied = pass.occupied
        fun addIdentifier(name: String, color: Color) {
            if (name.isBlank()) return
            var start = line.indexOf(name)
            while (start >= 0) {
                val e = start + name.length
                if (line.isIdentifierBoundary(start - 1) && line.isIdentifierBoundary(e) && (start until e).none { occupied[it] }) {
                    pass.add(start, e, color)
                }
                start = line.indexOf(name, e)
            }
        }
        semanticIdentifierColors.entries.sortedByDescending { it.key.length }.forEach { (n, c) -> addIdentifier(n, c) }
        declarationSymbols.forEach { addIdentifier(it.name, semanticColor(it.kind, palette)) }
        return LineHighlight(pass.tokens.sortedBy { it.start }, end)
    }

    /** State at the end of [line] given the state at its start. Much cheaper than [highlightWithState] (no regex rules). */
    fun endState(languageId: String, line: String, startState: Int): Int {
        val profile = LanguageProfiles.get(languageId)
        if (!profile.stateful) return 0
        if (line.isEmpty()) return emptyLineState(profile, startState)
        return LinePass(profile, line, DarkPalette, true, null).run(startState)
    }

    private fun emptyLineState(profile: LanguageProfile, state: Int): Int = when {
        profile.http && state in 1000..1999 -> 2000 + (state - 1000) * 1000
        else -> state
    }

    private class LinePass(val profile: LanguageProfile, val line: String, val palette: SyntaxColorPalette, val light: Boolean, val hook: VariableHook?) {
        val tokens = ArrayList<SyntaxToken>()
        val occupied = BooleanArray(line.length)

        /** Fills only still-free sub-ranges so e.g. a string is split around `{{variables}}`. */
        fun add(start: Int, endExclusive: Int, color: Color) {
            if (light) return
            val end = endExclusive.coerceAtMost(line.length)
            var i = start.coerceAtLeast(0)
            while (i < end) {
                if (occupied[i]) { i++; continue }
                var j = i
                while (j < end && !occupied[j]) j++
                tokens += SyntaxToken(i, j, color)
                for (k in i until j) occupied[k] = true
                i = j
            }
        }

        fun run(startState: Int): Int {
            if (!light && hook != null && line.contains("{{")) {
                for (m in hook.pattern.findAll(line)) {
                    val name = m.groupValues.getOrNull(1).orEmpty().trim()
                    add(m.range.first, m.range.last + 1, palette.variableColor(hook.resolver(name)))
                }
            }
            return if (profile.http) http(startState) else code(startState)
        }

        fun applyRule(rule: TokenRule) {
            for (m in rule.regex.findAll(line)) {
                val range = when {
                    rule.group == 0 -> m.range
                    rule.group > 0 -> m.groups[rule.group]?.takeIf { it.value.isNotEmpty() }?.range ?: continue
                    else -> m.groups.drop(1).filterNotNull().filter { it.value.isNotEmpty() }
                        .maxByOrNull { it.range.last - it.range.first }?.range ?: m.range
                }
                add(range.first, range.last + 1, palette.color(rule.role))
            }
        }

        fun code(startState: Int): Int {
            var state = startState
            var from = 0
            if (state != 0) {
                val r = continuation(state)
                from = r.first; state = r.second
            }
            if (!light) for (r in profile.priorityRules) applyRule(r)
            if (state == 0) state = scan(from)
            if (!light) {
                if (profile.highlightNumbers) for (m in numberPattern.findAll(line)) add(m.range.first, m.range.last + 1, palette.numberLiteral)
                for (r in profile.plainRules) applyRule(r)
            }
            return state
        }

        /** Finishes the construct that [state] says is open; returns where scanning resumes and the state there. */
        fun continuation(state: Int): Pair<Int, Int> {
            when {
                state == 1 -> {
                    val close = profile.blockComment?.second ?: return 0 to 0
                    val e = line.indexOf(close)
                    if (e < 0) { add(0, line.length, palette.comment); return line.length to 1 }
                    add(0, e + close.length, palette.comment)
                    return e + close.length to 0
                }
                state in 2..39 -> {
                    val d = profile.multilineStrings.getOrNull(state - 2) ?: return 0 to 0
                    val e = findClose(line, 0, d.close, d.raw)
                    if (e < 0) { add(0, line.length, palette.stringLiteral); return line.length to state }
                    add(0, e + d.close.length, palette.stringLiteral)
                    return e + d.close.length to 0
                }
                state == 40 || state == 41 -> {
                    val fence = if (state == 40) "```" else "~~~"
                    val t = line.trimStart()
                    if (t.startsWith(fence) && t.all { it == fence[0] || it.isWhitespace() }) { add(0, line.length, palette.keyword); return line.length to 0 }
                    add(0, line.length, palette.stringLiteral)
                    return line.length to state
                }
                state in 100..999 && profile.yamlBlockScalars -> {
                    if (line.isBlank()) return line.length to state
                    if (indentOf(line) > state - 100) { add(0, line.length, palette.stringLiteral); return line.length to state }
                    return 0 to 0
                }
            }
            return 0 to 0
        }

        fun scan(from: Int): Int {
            val block = profile.blockComment
            if (profile.fences && from == 0) {
                val t = line.trimStart()
                if (line.length - t.length <= 3 && (t.startsWith("```") || t.startsWith("~~~"))) {
                    add(0, line.length, palette.keyword)
                    return if (t[0] == '`') 40 else 41
                }
            }
            val noStrings = profile.lineComments.isEmpty() && block == null && profile.stringQuotes.isEmpty() && profile.multilineStrings.isEmpty()
            var i = from
            var state = 0
            if (!noStrings) scanning@ while (i < line.length) {
                val c = line[i]
                if (block != null && line.startsWith(block.first, i)) {
                    val e = line.indexOf(block.second, i + block.first.length)
                    if (e < 0) { add(i, line.length, palette.comment); state = 1; break@scanning }
                    add(i, e + block.second.length, palette.comment); i = e + block.second.length; continue
                }
                val lc = profile.lineComments.firstOrNull { line.startsWith(it, i) }
                if (lc != null && !(profile.commentNeedsLeadingSpace && i > 0 && !line[i - 1].isWhitespace())) {
                    add(i, line.length, palette.comment); break@scanning
                }
                for ((idx, d) in profile.multilineStrings.withIndex()) {
                    if (!line.startsWith(d.open, i)) continue
                    val e = findClose(line, i + d.open.length, d.close, d.raw)
                    if (e < 0) { add(i, line.length, palette.stringLiteral); state = 2 + idx; break@scanning }
                    add(i, e + d.close.length, palette.stringLiteral); i = e + d.close.length
                    continue@scanning
                }
                if (c in profile.stringQuotes && (!profile.quotesNeedBoundary || i == 0 || line[i - 1].isWhitespace() || line[i - 1] in "[{,:(")) {
                    var j = i + 1
                    while (j < line.length) {
                        if (line[j] == '\\') { j += 2; continue }
                        if (line[j] == c) { j++; break }
                        j++
                    }
                    val end = j.coerceAtMost(line.length)
                    add(i, end, palette.stringLiteral); i = end; continue
                }
                i++
            }
            if (state == 0 && profile.yamlBlockScalars) {
                val t = line.trimStart()
                if (!t.startsWith("#")) {
                    val m = yamlScalarHeader.find(line)
                    if (m != null) {
                        val g = m.groups[1]!!
                        add(g.range.first, g.range.last + 1, palette.keyword)
                        state = 100 + indentOf(line).coerceAtMost(899)
                    }
                }
            }
            return state
        }

        // ---- HTTP messages: start line, headers, body (highlighted by the Content-Type seen in the headers) ----
        fun http(s0: Int): Int {
            var s = s0
            val embedded = Languages.embeddedBodyLanguages
            if (s >= 2000) {
                val idx = (s - 2000) / 1000
                val inner = (s - 2000) % 1000
                if (!isMessageStart(line)) {
                    val lang = embedded.getOrElse(idx) { Languages.PLAIN }
                    if (lang == Languages.PLAIN) return s
                    val sub = LinePass(LanguageProfiles.get(lang), line, palette, light, null)
                    val e = sub.run(inner)
                    if (!light) sub.tokens.forEach { add(it.start, it.endExclusive, it.color) }
                    return 2000 + idx * 1000 + e
                }
                s = 0
            }
            if (s == 0) {
                if (line.startsWith("#") || line.startsWith("//")) { add(0, line.length, palette.comment); return 0 }
                val st = statusLine.matchEntire(line)
                if (st != null) {
                    add(st.groups[1]!!.range.first, st.groups[1]!!.range.last + 1, palette.typeSymbol)
                    add(st.groups[2]!!.range.first, st.groups[2]!!.range.last + 1, palette.numberLiteral)
                    return 1000
                }
                val rq = requestLine.matchEntire(line)
                if (rq != null) {
                    add(rq.groups[1]!!.range.first, rq.groups[1]!!.range.last + 1, palette.keyword)
                    add(rq.groups[2]!!.range.first, rq.groups[2]!!.range.last + 1, palette.valueSymbol)
                    rq.groups[3]?.let { add(it.range.first, it.range.last + 1, palette.typeSymbol) }
                    return 1000
                }
                return 0
            }
            var idx = s - 1000
            if (line.isBlank()) return 2000 + idx * 1000
            if (line.startsWith("#")) { add(0, line.length, palette.comment); return s }
            val h = headerLine.matchEntire(line)
            if (h != null) {
                val name = h.groups[1]!!
                add(name.range.first, name.range.last + 1, palette.property)
                if (name.value.equals("content-type", ignoreCase = true)) {
                    val lang = Languages.forContentType(h.groups[2]!!.value)
                    idx = embedded.indexOf(lang).coerceAtLeast(0)
                }
            }
            return 1000 + idx
        }
    }

    private val yamlScalarHeader = Regex("""(?:^|[\s:])([|>][+-]?[0-9]?[+-]?)\s*(?:#.*)?$""")
    private val statusLine = Regex("""(HTTP/\d(?:\.\d)?)\s+(\d{3})\b.*""")
    private val requestLine = Regex("""([A-Z]{3,10})\s+(\S+)(?:\s+(HTTP/\d(?:\.\d)?))?\s*""")
    private val headerLine = Regex("""([^\s:#][^:]*?)\s*:\s*(.*)""")
    private fun isMessageStart(line: String) = line.startsWith("###") || (line.startsWith("HTTP/") && statusLine.matches(line))

    private fun indentOf(line: String): Int {
        var w = 0
        for (ch in line) { if (ch == ' ') w++ else if (ch == '\t') w += 4 else break }
        return w
    }

    private fun findClose(line: String, from: Int, close: String, raw: Boolean): Int {
        var j = from
        while (j < line.length) {
            if (!raw && line[j] == '\\') { j += 2; continue }
            if (line.startsWith(close, j)) return j
            j++
        }
        return -1
    }

    private fun semanticColor(kind: SymbolKind, palette: SyntaxColorPalette): Color = when (kind) {
        SymbolKind.Function -> palette.functionSymbol
        SymbolKind.Class, SymbolKind.Interface, SymbolKind.Struct, SymbolKind.Union, SymbolKind.Enum, SymbolKind.TypeAlias -> palette.typeSymbol
        SymbolKind.Constant, SymbolKind.Variable -> palette.valueSymbol
    }

    private fun String.isIdentifierBoundary(index: Int): Boolean =
        index !in indices || !(this[index].isLetterOrDigit() || this[index] == '_' || this[index] == '$')
}
