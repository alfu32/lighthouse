package lh.editor

/** Pure, linear-time pretty-printers/minifiers. They never change string contents. */
object Formatters {
    /** Pretty-print JSON; null if the text has unbalanced brackets or an unterminated string. */
    fun prettyJson(text: String, indent: Int = 2): String? {
        val out = StringBuilder(text.length + text.length / 4)
        val stack = ArrayList<Char>()
        var depth = 0
        var i = 0
        val n = text.length
        var afterOpen = false // just emitted '{' or '[' (so '}' / ']' stays compact)
        var topLevelValues = 0

        fun newline() { out.append('\n'); repeat(depth * indent) { out.append(' ') } }

        while (i < n) {
            val c = text[i]
            when {
                c.isWhitespace() -> i++
                c == '"' -> {
                    if (depth == 0 && topLevelValues++ > 0) out.append('\n')
                    else if (afterOpen) { newline(); afterOpen = false }
                    val end = stringEnd(text, i) ?: return null
                    out.append(text, i, end)
                    i = end
                }
                c == '{' || c == '[' -> {
                    if (depth == 0 && topLevelValues++ > 0) out.append('\n')
                    else if (afterOpen) newline()
                    out.append(c); stack += c; depth++; afterOpen = true; i++
                }
                c == '}' || c == ']' -> {
                    val open = stack.removeLastOrNull() ?: return null
                    if ((open == '{') != (c == '}')) return null
                    depth--
                    if (!afterOpen) newline()
                    out.append(c); afterOpen = false; i++
                }
                c == ',' -> { out.append(','); newline(); afterOpen = false; i++ }
                c == ':' -> { out.append(": "); i++ }
                else -> {
                    if (depth == 0 && topLevelValues++ > 0) out.append('\n')
                    else if (afterOpen) { newline(); afterOpen = false }
                    val start = i
                    while (i < n && !text[i].isWhitespace() && text[i] !in ",:{}[]\"") i++
                    out.append(text, start, i)
                }
            }
        }
        if (stack.isNotEmpty()) return null
        return out.toString()
    }

    /** Remove insignificant whitespace; null if a string is unterminated. */
    fun minifyJson(text: String): String? {
        val out = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '"') {
                val end = stringEnd(text, i) ?: return null
                out.append(text, i, end)
                i = end
            } else {
                if (!c.isWhitespace()) out.append(c)
                i++
            }
        }
        return out.toString()
    }

    /** Index after the closing quote of the string starting at [start], or null if unterminated. */
    private fun stringEnd(text: String, start: Int): Int? {
        var i = start + 1
        while (i < text.length) {
            when (text[i]) {
                '\\' -> i += 2
                '"' -> return i + 1
                '\n' -> return null
                else -> i++
            }
        }
        return null
    }

    // ---- XML -----------------------------------------------------------------------------------

    private enum class T { OPEN, CLOSE, SELF, TEXT, OTHER }
    private class Tok(val type: T, val start: Int, val end: Int, val name: String = "")

    /** Pretty-print XML/HTML-like markup; null on mismatched tags or unterminated constructs. */
    fun prettyXml(text: String, indent: Int = 2): String? {
        val toks = tokenizeXml(text) ?: return null
        val out = StringBuilder(text.length + text.length / 3)
        var depth = 0
        val names = ArrayList<String>()
        var i = 0
        fun line() { if (out.isNotEmpty()) out.append('\n'); repeat(depth * indent) { out.append(' ') } }
        while (i < toks.size) {
            val t = toks[i]
            when (t.type) {
                T.OTHER, T.SELF -> { line(); out.append(text, t.start, t.end); i++ }
                T.TEXT -> { line(); out.append(text.substring(t.start, t.end).trim()); i++ }
                T.OPEN -> {
                    val next = toks.getOrNull(i + 1)
                    val after = toks.getOrNull(i + 2)
                    if (next != null && next.type == T.CLOSE && next.name == t.name) {
                        line(); out.append(text, t.start, t.end); out.append(text, next.start, next.end); i += 2
                    } else if (next != null && next.type == T.TEXT && after != null && after.type == T.CLOSE && after.name == t.name) {
                        line(); out.append(text, t.start, t.end)
                        out.append(text.substring(next.start, next.end).trim())
                        out.append(text, after.start, after.end); i += 3
                    } else {
                        line(); out.append(text, t.start, t.end); names += t.name; depth++; i++
                    }
                }
                T.CLOSE -> {
                    if (names.removeLastOrNull() != t.name) return null
                    depth--; line(); out.append(text, t.start, t.end); i++
                }
            }
        }
        if (names.isNotEmpty()) return null
        return out.toString()
    }

    private fun tokenizeXml(text: String): List<Tok>? {
        val toks = ArrayList<Tok>()
        var i = 0
        val n = text.length
        while (i < n) {
            if (text[i] != '<') {
                val start = i
                while (i < n && text[i] != '<') i++
                if (text.substring(start, i).isNotBlank()) toks += Tok(T.TEXT, start, i)
                continue
            }
            when {
                text.startsWith("<!--", i) -> { val e = text.indexOf("-->", i + 4); if (e < 0) return null; toks += Tok(T.OTHER, i, e + 3); i = e + 3 }
                text.startsWith("<![CDATA[", i) -> { val e = text.indexOf("]]>", i); if (e < 0) return null; toks += Tok(T.OTHER, i, e + 3); i = e + 3 }
                text.startsWith("<?", i) -> { val e = text.indexOf("?>", i); if (e < 0) return null; toks += Tok(T.OTHER, i, e + 2); i = e + 2 }
                text.startsWith("<!", i) -> { val e = tagEnd(text, i) ?: return null; toks += Tok(T.OTHER, i, e); i = e }
                else -> {
                    val e = tagEnd(text, i) ?: return null
                    val closing = text.startsWith("</", i)
                    val selfClosing = text[e - 2] == '/'
                    var ns = i + (if (closing) 2 else 1)
                    var ne = ns
                    while (ne < e && !text[ne].isWhitespace() && text[ne] != '>' && text[ne] != '/') ne++
                    val name = text.substring(ns, ne)
                    toks += Tok(if (closing) T.CLOSE else if (selfClosing) T.SELF else T.OPEN, i, e, name)
                    i = e
                }
            }
        }
        return toks
    }

    /** Index after the `>` ending the tag at [start], skipping quoted attribute values. */
    private fun tagEnd(text: String, start: Int): Int? {
        var i = start + 1
        var quote = 0.toChar()
        while (i < text.length) {
            val c = text[i]
            if (quote != 0.toChar()) { if (c == quote) quote = 0.toChar() }
            else if (c == '"' || c == '\'') quote = c
            else if (c == '>') return i + 1
            i++
        }
        return null
    }
}
