package lh.editor

import java.awt.Color

/** Test helpers: tokenizes whole documents (carrying the per-line state) with a palette whose roles have distinct colours. */
object LangSupport {
    val roleColors: Map<TokenRole, Color> = TokenRole.entries.withIndex().associate { (i, r) -> r to Color(0x10 + i * 0x0b, 0x20 + i * 0x07, 0x30 + i * 0x05) }
    val palette = SyntaxColorPalette(
        default = Color.WHITE, keyword = roleColors.getValue(TokenRole.Keyword), comment = roleColors.getValue(TokenRole.Comment),
        stringLiteral = roleColors.getValue(TokenRole.String), numberLiteral = roleColors.getValue(TokenRole.Number),
        variable = roleColors.getValue(TokenRole.Variable), variableUnresolved = Color.RED,
        functionSymbol = roleColors.getValue(TokenRole.Function), typeSymbol = roleColors.getValue(TokenRole.Type),
        valueSymbol = roleColors.getValue(TokenRole.Value), property = roleColors.getValue(TokenRole.Property),
        tag = roleColors.getValue(TokenRole.Tag), attribute = roleColors.getValue(TokenRole.Attribute),
        inserted = roleColors.getValue(TokenRole.Inserted), deleted = roleColors.getValue(TokenRole.Deleted),
    )

    fun fixture(name: String): String =
        LangSupport::class.java.getResourceAsStream("/lang/$name")!!.readBytes().toString(Charsets.UTF_8)

    /** Per-line token lists of [text], threading the scanner state like the editor does. */
    fun tokenize(lang: String, text: String): List<List<SyntaxToken>> {
        var state = 0
        return text.split("\n").map { line ->
            val r = RegexSyntaxHighlighter.highlightWithState(lang, line, state, palette = palette, variableHook = null)
            state = r.endState
            r.tokens
        }
    }

    /** The role of the first character of the [nth] occurrence of [needle] (null = default colour). */
    fun roleAt(lang: String, text: String, needle: String, nth: Int = 0): TokenRole? {
        var from = 0
        var idx = -1
        repeat(nth + 1) { idx = text.indexOf(needle, from); require(idx >= 0) { "'$needle' #$nth not in sample" }; from = idx + 1 }
        val lines = text.split("\n")
        var line = 0
        var off = idx
        while (off > lines[line].length) { off -= lines[line].length + 1; line++ }
        val tokens = tokenize(lang, text)[line]
        val color = tokens.firstOrNull { off >= it.start && off < it.endExclusive }?.color ?: return null
        return roleColors.entries.first { it.value == color }.key
    }

    fun dump(lang: String, text: String): String = tokenize(lang, text).withIndex().joinToString("\n") { (i, tokens) ->
        val line = text.split("\n")[i]
        "%3d: ".format(i) + (if (tokens.isEmpty()) line else tokens.joinToString(" | ") { t -> "${roleColors.entries.first { it.value == t.color }.key.name.take(3)}«${line.substring(t.start, t.endExclusive)}»" })
    }
}
