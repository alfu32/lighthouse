package lh.vars.text

import lh.model.KeyValue

/**
 * `Header-Name: value` text for a header table.
 *
 * ```
 * Content-Type: application/json
 * Authorization: Bearer {{token}}          values may contain colons and {{expressions}} (a colon inside {{ }} never splits)
 * # X-Debug: 1                             a row starting with `#` or `//` whose rest is `Valid-Token: value` = DISABLED row
 * # any other comment text                 a plain comment, ignored
 * X-Long: first part
 *   second part                            a continuation line (leading whitespace) is joined with one space
 * ```
 * Case is preserved, duplicate names are allowed (`Set-Cookie`), the secret flag is not representable (the UI keeps it).
 */
internal object HeadersCodec {
    private val TOKEN = Regex("^[!#$%&'*+.^_`|~0-9A-Za-z-]+$")

    fun parse(text: String): ParseResult<List<KeyValue>> {
        val out = ArrayList<KeyValue>()
        val issues = ArrayList<TextIssue>()
        var lastIsHeader = false
        text.lines().forEachIndexed { idx, raw ->
            val lineNo = idx + 1
            if (raw.isBlank()) { lastIsHeader = false; return@forEachIndexed }
            // continuation of the previous header value
            if ((raw[0] == ' ' || raw[0] == '\t') && lastIsHeader && out.isNotEmpty()) {
                val prev = out.last()
                out[out.lastIndex] = prev.copy(value = (prev.value + " " + raw.trim()).trim())
                return@forEachIndexed
            }
            var line = raw.trim()
            var enabled = true
            if (line.startsWith("#") || line.startsWith("//")) {
                line = line.removePrefix("#").removePrefix("//").trim()
                val split = splitAt(line)
                if (split == null || !TOKEN.matches(split.first.trimEnd())) { lastIsHeader = false; return@forEachIndexed } // a comment
                enabled = false
            }
            val colon = splitAt(line)
            if (colon == null) {
                issues += TextIssue(lineNo, 1, "expected 'Header-Name: value'")
                lastIsHeader = false
                return@forEachIndexed
            }
            val name = colon.first.trim()
            val col = raw.indexOf(name).coerceAtLeast(0) + 1
            if (name.isEmpty()) { issues += TextIssue(lineNo, col, "missing header name before ':'"); lastIsHeader = false; return@forEachIndexed }
            if (enabled && !TOKEN.matches(name.removePrefix(":")) && !isTemplate(name)) issues += TextIssue(lineNo, col, "'$name' is not a valid header name")
            out += KeyValue(name, colon.second.trim(), enabled)
            lastIsHeader = true
        }
        return ParseResult(out, issues)
    }

    fun format(headers: List<KeyValue>): String = buildString {
        for (h in headers) {
            if (!h.enabled) append("# ")
            append(h.key)
            append(':')
            if (h.value.isNotEmpty()) {
                // a value spanning lines is written as an obs-fold continuation
                append(' ').append(h.value.replace("\r\n", "\n").replace("\n", "\n  "))
            }
            append('\n')
        }
    }

    /** `{{...}}` in a name (e.g. `{{hdr}}`) is accepted as a template. */
    private fun isTemplate(name: String) = name.contains("{{") && name.contains("}}")

    /** Splits at the first `:` that is not inside `{{ }}` (a pseudo-header such as `:authority` keeps its leading colon). */
    internal fun splitAt(line: String): Pair<String, String>? {
        var depth = 0
        var i = if (line.startsWith(":")) 1 else 0
        while (i < line.length) {
            when {
                line.startsWith("{{", i) -> { depth++; i += 2; continue }
                line.startsWith("}}", i) && depth > 0 -> { depth--; i += 2; continue }
                line[i] == ':' && depth == 0 -> return line.substring(0, i) to line.substring(i + 1)
            }
            i++
        }
        return null
    }
}
