package lh.vars.text

import lh.model.KeyValue

/**
 * `.properties`-style variable table.
 *
 * ```
 * # comment            (also `! comment`)
 * name=value           value runs to the end of the line; leading whitespace after `=` and trailing whitespace are trimmed
 * @secret name=value   secret flag
 * #! name=value        disabled row   (`#! @secret name=value` = disabled secret; `#! some words` is just a comment)
 * ```
 * Escapes in values: `\\`, `\n`, `\r`, `\t`, `\uXXXX`; any other backslash sequence is kept literally (so `C:\Users` and
 * regexes survive untouched). A value is never re-interpreted: `{{expr}}` is stored verbatim.
 */
internal object PropertiesCodec {
    private const val SECRET = "@secret"
    private val NAME_BAD = Regex("[\\s{}]")

    fun parse(text: String): ParseResult<List<KeyValue>> {
        val out = ArrayList<KeyValue>()
        val issues = ArrayList<TextIssue>()
        val seen = HashMap<String, Int>()
        text.lines().forEachIndexed { idx, raw ->
            val lineNo = idx + 1
            var line = raw.trim()
            if (line.isEmpty()) return@forEachIndexed
            var enabled = true
            if (line.startsWith("#!")) {
                enabled = false
                line = line.removePrefix("#!").trim()
                // `#! free text` (no `=`) is a comment, not a disabled row
                if (!line.contains('=')) return@forEachIndexed
            } else if (line.startsWith("#") || line.startsWith("!")) return@forEachIndexed
            var secret = false
            if (line == SECRET || line.startsWith("$SECRET ") || line.startsWith("$SECRET\t")) {
                secret = true
                line = line.removePrefix(SECRET).trim()
            }
            val eq = line.indexOf('=')
            if (eq < 0) { issues += TextIssue(lineNo, 1, "expected name=value"); return@forEachIndexed }
            val name = line.substring(0, eq).trim()
            val col = raw.indexOf(name).coerceAtLeast(0) + 1
            if (name.isEmpty()) { issues += TextIssue(lineNo, col, "missing variable name before '='"); return@forEachIndexed }
            if (NAME_BAD.containsMatchIn(name)) issues += TextIssue(lineNo, col, "variable name '$name' must not contain whitespace or braces")
            val value = unescape(line.substring(eq + 1).trimStart())
            if (enabled) {
                seen[name]?.let { first -> issues += TextIssue(lineNo, col, "duplicate variable '$name' (first defined on line $first; the later one wins)") }
                seen.putIfAbsent(name, lineNo)
            }
            out += KeyValue(name, value, enabled, secret)
        }
        return ParseResult(out, issues)
    }

    fun format(vars: List<KeyValue>): String = buildString {
        for (v in vars) {
            if (!v.enabled) append("#! ")
            if (v.secret) append(SECRET).append(' ')
            append(v.key).append('=').append(escape(v.value)).append('\n')
        }
    }

    internal fun escape(value: String): String {
        val sb = StringBuilder(value.length + 8)
        for ((i, c) in value.withIndex()) {
            when {
                c == '\\' -> {
                    // only a backslash that would read back as an escape must be doubled; `C:\Users` stays as is
                    val next = value.getOrNull(i + 1)
                    val readsAsEscape = next != null && (next in "\\nrtu\n\r" || ((next == ' ' || next == '\t') && i + 1 == value.length - 1))
                    if (readsAsEscape) sb.append("\\\\") else sb.append('\\')
                }
                c == '\n' -> sb.append("\\n")
                c == '\r' -> sb.append("\\r")
                (c == ' ' || c == '\t') && (i == 0 || i == value.length - 1) -> sb.append("\\u%04x".format(c.code))
                else -> sb.append(c)
            }
        }
        return sb.toString()
    }

    internal fun unescape(s: String): String {
        if (s.indexOf('\\') < 0) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c != '\\' || i == s.length - 1) { sb.append(c); i++; continue }
            when (val n = s[i + 1]) {
                '\\' -> { sb.append('\\'); i += 2 }
                'n' -> { sb.append('\n'); i += 2 }
                'r' -> { sb.append('\r'); i += 2 }
                't' -> { sb.append('\t'); i += 2 }
                'u' -> {
                    val hex = s.substring(i + 2).take(4)
                    if (hex.length == 4 && hex.all { it in "0123456789abcdefABCDEF" }) { sb.append(hex.toInt(16).toChar()); i += 6 }
                    else { sb.append('\\').append(n); i += 2 }
                }
                else -> { sb.append('\\').append(n); i += 2 }
            }
        }
        return sb.toString()
    }
}
