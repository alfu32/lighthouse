package lh.vars.text

import com.charleskorn.kaml.Yaml
import com.charleskorn.kaml.YamlException
import com.charleskorn.kaml.YamlList
import com.charleskorn.kaml.YamlMap
import com.charleskorn.kaml.YamlNode
import com.charleskorn.kaml.YamlNull
import com.charleskorn.kaml.YamlScalar
import com.charleskorn.kaml.YamlTaggedNode
import lh.model.KeyValue

/**
 * YAML variable table. Nested maps flatten to ABSOLUTE dotted names, so
 * ```
 * scope:
 *   subscope:
 *     var1: value/{{expression}}
 *     var2: !secret hunter2
 *     var3: !disabled old value
 * ```
 * defines `scope.subscope.var1`, `scope.subscope.var2` (secret), `scope.subscope.var3` (disabled); a flat key `"a.b": x` is the
 * same variable as `a:` / `b: x`. A tag on a map applies to everything below it. Tags: `!secret`, `!disabled`, `!disabled-secret`.
 * Scalars keep their source text (`42`, `true`), `{{expr}}` values need no quotes, block scalars (`|`, `>`) work, an empty value
 * (`k:`, `null`, `~`) is the empty string. Lists are not variables (reported).
 */
internal object YamlVarsCodec {
    private val yaml = Yaml.default

    // ---- parse -----------------------------------------------------------------------------------------------

    fun parse(text: String): ParseResult<List<KeyValue>> {
        // nothing but blank lines and comments is an empty table (kaml reports an empty document as an error)
        if (text.lineSequence().all { it.isBlank() || it.trimStart().startsWith("#") || it.trim() == "---" }) return ParseResult(emptyList())
        val issues = ArrayList<TextIssue>()
        val out = ArrayList<KeyValue>()
        val node: YamlNode = try {
            yaml.parseToYamlNode(quoteExpressions(text))
        } catch (e: YamlException) {
            return ParseResult(emptyList(), listOf(TextIssue(e.line.coerceAtLeast(1), e.column.coerceAtLeast(0), "invalid YAML: " + e.message.orEmpty().lineSequence().first())))
        } catch (e: Exception) {
            return ParseResult(emptyList(), listOf(TextIssue(1, 0, "invalid YAML: " + (e.message ?: e::class.simpleName).orEmpty().lineSequence().first())))
        }
        walk(node, "", Flags(), out, issues, root = true)
        // duplicate names (a flat `a.b` next to a nested a/b)
        val seen = HashMap<String, Int>()
        out.forEachIndexed { i, kv -> if (kv.enabled) { seen[kv.key]?.let { _ -> issues += TextIssue(1, 0, "duplicate variable '${kv.key}' (the later one wins)") }; seen.putIfAbsent(kv.key, i) } }
        return ParseResult(out, issues)
    }

    private data class Flags(val enabled: Boolean = true, val secret: Boolean = false)

    private fun walk(node: YamlNode, path: String, inherited: Flags, out: MutableList<KeyValue>, issues: MutableList<TextIssue>, root: Boolean = false) {
        var flags = inherited
        var n = node
        while (n is YamlTaggedNode) {
            flags = applyTag(n.tag, flags, n, issues)
            n = n.innerNode
        }
        when (n) {
            is YamlMap -> for ((k, v) in n.entries) {
                val name = k.content
                if (name.isEmpty()) { issues += TextIssue(k.location.line, k.location.column, "empty variable name"); continue }
                walk(v, if (path.isEmpty()) name else "$path.$name", flags, out, issues)
            }
            is YamlScalar -> if (root) issues += TextIssue(n.location.line, n.location.column, "expected 'name: value' entries, found a bare value") else out += KeyValue(path, n.content, flags.enabled, flags.secret)
            is YamlNull -> if (!root) out += KeyValue(path, "", flags.enabled, flags.secret)
            is YamlList -> issues += TextIssue(n.location.line, n.location.column, if (path.isEmpty()) "a list is not a variable table" else "'$path' is a list; variables must be 'name: value' (lists are not supported)")
            else -> issues += TextIssue(n.location.line, n.location.column, "unsupported YAML node")
        }
    }

    private fun applyTag(tag: String, f: Flags, at: YamlNode, issues: MutableList<TextIssue>): Flags = when (tag.removePrefix("!")) {
        "secret" -> f.copy(secret = true)
        "disabled", "off" -> f.copy(enabled = false)
        "disabled-secret", "off-secret" -> f.copy(enabled = false, secret = true)
        else -> { issues += TextIssue(at.location.line, at.location.column, "unknown tag '$tag' (use !secret, !disabled or !disabled-secret)"); f }
    }

    /**
     * `key: {{x}}` would read as a YAML flow mapping, so a plain value that STARTS with `{{` is quoted before parsing. Line numbers
     * never change. Block scalars (`|`, `>`) are left alone.
     */
    internal fun quoteExpressions(text: String): String {
        val lines = text.split("\n")
        val out = ArrayList<String>(lines.size)
        var blockParentIndent = -1
        for (line in lines) {
            val indent = line.length - line.trimStart().length
            if (blockParentIndent >= 0) {
                if (line.isBlank() || indent > blockParentIndent) { out += line; continue }
                blockParentIndent = -1
            }
            val m = ENTRY.matchEntire(line)
            if (m == null) { out += line; continue }
            val head = m.groupValues[1]        // `<indent>key:` plus the space(s)
            var value = m.groupValues[2]
            var tag = ""
            if (value.startsWith("!")) {
                val sp = value.indexOfFirst { it == ' ' || it == '\t' }
                if (sp > 0) { tag = value.substring(0, sp + 1); value = value.substring(sp + 1).trimStart() }
            }
            when {
                value.startsWith("|") || value.startsWith(">") -> { blockParentIndent = indent; out += line }
                value.startsWith("{{") -> out += head + tag + "'" + value.trimEnd().replace("'", "''") + "'"
                else -> out += line
            }
        }
        return out.joinToString("\n")
    }

    // `   key:   value` where key is plain or quoted and has no unquoted colon followed by a space
    private val ENTRY = Regex("""^(\s*(?:"(?:[^"\\]|\\.)*"|'(?:[^']|'')*'|[^\s#:'"\-\[{!&*|>%@`][^:]*?|-[^\s:][^:]*?)\s*:[ \t]+)(\S.*)$""")

    // ---- format ----------------------------------------------------------------------------------------------

    fun format(vars: List<KeyValue>): String {
        // later duplicates win in a VariableContext, so keep the last definition of each name
        val lastIndex = HashMap<String, Int>()
        vars.forEachIndexed { i, v -> lastIndex[v.key] = i }
        val items = vars.filterIndexed { i, v -> lastIndex[v.key] == i && v.key.isNotEmpty() }
        val names = items.map { it.key }.toSet()

        val sb = StringBuilder()
        if (items.size < vars.size) sb.append("# note: duplicate or empty variable names were left out; the later definition wins\n")
        var flatNote = false

        val open = ArrayList<String>()            // the scope path currently open
        val everOpened = HashSet<String>()        // dotted paths of every scope written so far (a YAML key cannot be repeated)
        for (v in items) {
            val segs = v.key.split('.')
            // Nestable: dotted, no empty segment, and no proper prefix of it is itself a variable (a=1 next to a.b=2 cannot nest)
            val nestable = segs.size > 1 && segs.none { it.isEmpty() } &&
                (1 until segs.size).none { segs.take(it).joinToString(".") in names }
            val path = if (nestable) segs.dropLast(1) else emptyList()
            var common = 0
            while (common < open.size && common < path.size && open[common] == path[common]) common++
            // re-opening a scope that was already written and closed would repeat its key: write this name flat instead
            val reopens = nestable && (common until path.size).any { path.take(it + 1).joinToString(".") in everOpened }
            val flat = !nestable || reopens
            if (segs.size > 1 && flat) flatNote = true
            val keep = if (flat) 0 else common
            while (open.size > keep) open.removeAt(open.size - 1)
            if (!flat) for (d in common until path.size) {
                sb.append("  ".repeat(open.size)).append(keyText(path[d])).append(":\n")
                open += path[d]
                everOpened += open.joinToString(".")
            }
            val indent = "  ".repeat(open.size)
            sb.append(indent).append(if (flat) keyText(v.key, forceQuote = segs.size > 1) else keyText(segs.last())).append(": ")
            appendValue(sb, v, indent)
        }
        if (flatNote) sb.insert(0, "# note: a name that is both a value and a scope (or whose scope was already written) is a flat quoted key\n")
        return sb.toString()
    }

    private val PLAIN_KEY = Regex("^[A-Za-z0-9_$][A-Za-z0-9_$-]*$")
    private val KEY_WORDS = setOf("null", "Null", "NULL", "true", "false", "True", "False", "TRUE", "FALSE", "yes", "no", "on", "off", "y", "n")
    private val NULL_WORDS = setOf("null", "Null", "NULL", "~")

    private fun keyText(segment: String, forceQuote: Boolean = false): String =
        if (!forceQuote && PLAIN_KEY.matches(segment) && segment !in KEY_WORDS) segment else dq(segment)

    private fun appendValue(sb: StringBuilder, v: KeyValue, indent: String) {
        val tag = when {
            !v.enabled && v.secret -> "!disabled-secret "
            !v.enabled -> "!disabled "
            v.secret -> "!secret "
            else -> ""
        }
        val value = v.value
        val blockable = value.contains('\n') && value.isNotBlank() && !value.startsWith("\n") &&
            value.none { it == '\r' || (it.code < 0x20 && it != '\n' && it != '\t') || it == '\u007f' }
        when {
            blockable -> {
                val trailing = value.length - value.trimEnd('\n').length
                val chomp = when (trailing) { 0 -> "-"; 1 -> ""; else -> "+" }
                // an explicit indentation indicator is needed when the first line itself starts with spaces
                val indicator = if (value.startsWith(" ")) "2" else ""
                sb.append(tag).append('|').append(indicator).append(chomp).append('\n')
                for (line in value.trimEnd('\n').split("\n")) sb.append(indent).append("  ").append(line).append('\n')
                repeat((trailing - 1).coerceAtLeast(0)) { sb.append('\n') }
            }
            value.isEmpty() -> sb.append(tag).append("\"\"\n")
            isPlainSafe(value) -> sb.append(tag).append(value).append('\n')
            else -> sb.append(tag).append(dq(value)).append('\n')
        }
    }

    /** True when [s] can be written as a plain YAML scalar and read back as exactly [s]. A leading `{{expr}}` is fine (see [quoteExpressions]). */
    private fun isPlainSafe(s: String): Boolean {
        if (s in NULL_WORDS || s != s.trim() || s.any { it.code < 0x20 || it == '\u007f' }) return false
        if (s.contains(": ") || s.contains(" #") || s.endsWith(":")) return false
        if (s.startsWith("---") || s.startsWith("...")) return false
        if (s.startsWith("{{")) return true
        val c = s[0]
        if (c in "?:,[]{}#&*!|>'\"%@`") return false
        if (c == '-' && (s.length == 1 || s[1] == ' ')) return false
        return true
    }

    /** Double-quoted YAML scalar. */
    private fun dq(s: String): String = buildString {
        append('"')
        for (c in s) when {
            c == '"' -> append("\\\"")
            c == '\\' -> append("\\\\")
            c == '\n' -> append("\\n")
            c == '\r' -> append("\\r")
            c == '\t' -> append("\\t")
            c.code < 0x20 || c == '\u007f' -> append("\\u%04x".format(c.code))
            else -> append(c)
        }
        append('"')
    }
}
