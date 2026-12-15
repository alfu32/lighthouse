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
    }
}

/** Stateless per-line tokenizer driven by [LanguageProfile]s. Pure logic: safe to call headless. */
object RegexSyntaxHighlighter {
    val DarkPalette = SyntaxColorPalette(
        default = Color(0xd4d4d4), keyword = Color(0xcc7832), comment = Color(0x6a9955),
        stringLiteral = Color(0xce9178), numberLiteral = Color(0xb5cea8),
        variable = Color(0xc586c0), variableUnresolved = Color(0xf48771),
        functionSymbol = Color(0xdcdcaa), typeSymbol = Color(0x4ec9b0), valueSymbol = Color(0x9cdcfe),
        property = Color(0x9cdcfe), tag = Color(0x569cd6), attribute = Color(0x9cdcfe),
        variableSecret = Color(0xe5c07b), variableDynamic = Color(0x8b9bb4), variableExternal = Color(0x6fb3b8),
    )
    val LightPalette = SyntaxColorPalette(
        default = Color(0x24292f), keyword = Color(0x8250df), comment = Color(0x6a737d),
        stringLiteral = Color(0x0a3069), numberLiteral = Color(0x0550ae),
        variable = Color(0x953800), variableUnresolved = Color(0xcf222e),
        functionSymbol = Color(0x6f42c1), typeSymbol = Color(0x007c83), valueSymbol = Color(0x005cc5),
        property = Color(0x0550ae), tag = Color(0x116329), attribute = Color(0x953800),
        variableSecret = Color(0x7d6608), variableDynamic = Color(0x6e7781), variableExternal = Color(0x0b6e75),
    )

    private val numberPattern = Regex("""\b\d+(?:\.\d+)?(?:[eE][+-]?\d+)?\b""")

    fun normalizeLanguage(languageId: String): String = LanguageProfiles.normalize(languageId)

    fun highlightLine(
        languageId: String,
        line: String,
        declarationSymbols: List<DeclarationSymbol> = emptyList(),
        semanticIdentifierColors: Map<String, Color> = emptyMap(),
        palette: SyntaxColorPalette = DarkPalette,
        variableHook: VariableHook? = VariableHook.Default,
    ): List<SyntaxToken> {
        if (line.isEmpty()) return emptyList()
        val profile = LanguageProfiles.get(languageId)
        val tokens = ArrayList<SyntaxToken>()
        val occupied = BooleanArray(line.length)

        /** Fills only still-free sub-ranges so e.g. a string is split around `{{variables}}`. */
        fun add(start: Int, endExclusive: Int, color: Color) {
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

        if (variableHook != null && line.contains("{{")) {
            for (m in variableHook.pattern.findAll(line)) {
                val name = m.groupValues.getOrNull(1).orEmpty().trim()
                val color = palette.variableColor(variableHook.resolver(name))
                add(m.range.first, m.range.last + 1, color)
            }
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
        profile.rules.filter { it.priority }.forEach(::applyRule)
        scanCommentsAndStrings(profile, line, palette, ::add)
        if (profile.highlightNumbers) {
            for (m in numberPattern.findAll(line)) add(m.range.first, m.range.last + 1, palette.numberLiteral)
        }
        profile.rules.filterNot { it.priority }.forEach(::applyRule)

        fun addIdentifier(name: String, color: Color) {
            if (name.isBlank()) return
            var start = line.indexOf(name)
            while (start >= 0) {
                val end = start + name.length
                if (line.isIdentifierBoundary(start - 1) && line.isIdentifierBoundary(end) && (start until end).none { occupied[it] }) {
                    add(start, end, color)
                }
                start = line.indexOf(name, end)
            }
        }
        semanticIdentifierColors.entries.sortedByDescending { it.key.length }.forEach { (n, c) -> addIdentifier(n, c) }
        declarationSymbols.forEach { addIdentifier(it.name, semanticColor(it.kind, palette)) }
        return tokens.sortedBy { it.start }
    }

    private fun scanCommentsAndStrings(
        profile: LanguageProfile,
        line: String,
        palette: SyntaxColorPalette,
        add: (Int, Int, Color) -> Unit,
    ) {
        val block = profile.blockComment
        if (profile.lineComments.isEmpty() && block == null && profile.stringQuotes.isEmpty()) return
        var i = 0
        while (i < line.length) {
            val c = line[i]
            if (block != null && line.startsWith(block.first, i)) {
                val e = line.indexOf(block.second, i + block.first.length)
                val end = if (e < 0) line.length else e + block.second.length
                add(i, end, palette.comment); i = end; continue
            }
            val lc = profile.lineComments.firstOrNull { line.startsWith(it, i) }
            if (lc != null && !(profile.commentNeedsLeadingSpace && i > 0 && !line[i - 1].isWhitespace())) {
                add(i, line.length, palette.comment); return
            }
            if (c in profile.stringQuotes) {
                if (profile.tripleQuote && c == '"' && line.startsWith("\"\"\"", i)) {
                    val e = line.indexOf("\"\"\"", i + 3)
                    val end = if (e < 0) line.length else e + 3
                    add(i, end, palette.stringLiteral); i = end; continue
                }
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
    }

    private fun semanticColor(kind: SymbolKind, palette: SyntaxColorPalette): Color = when (kind) {
        SymbolKind.Function -> palette.functionSymbol
        SymbolKind.Class, SymbolKind.Interface, SymbolKind.Struct, SymbolKind.Union, SymbolKind.Enum, SymbolKind.TypeAlias -> palette.typeSymbol
        SymbolKind.Constant, SymbolKind.Variable -> palette.valueSymbol
    }

    private fun String.isIdentifierBoundary(index: Int): Boolean =
        index !in indices || !(this[index].isLetterOrDigit() || this[index] == '_' || this[index] == '$')
}
