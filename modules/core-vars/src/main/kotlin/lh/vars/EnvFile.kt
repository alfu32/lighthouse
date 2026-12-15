package lh.vars

/**
 * Minimal `.env` parser (FR-ENV-06): `KEY=value`, `export KEY=value`, `#` comments,
 * single/double quoted values (double quotes support `\n`, `\"`, `\\`), blank lines ignored.
 */
object EnvFile {
    fun parse(text: String): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (raw in text.lineSequence()) {
            var line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) continue
            if (line.startsWith("export ")) line = line.removePrefix("export ").trim()
            val eq = line.indexOf('=')
            if (eq <= 0) continue
            val key = line.substring(0, eq).trim()
            if (key.isEmpty() || key.any { it.isWhitespace() }) continue
            out[key] = parseValue(line.substring(eq + 1).trim())
        }
        return out
    }

    private fun parseValue(v: String): String {
        if (v.length >= 2 && v.first() == '"') {
            val end = v.lastIndexOf('"')
            if (end > 0) return unescape(v.substring(1, end))
        }
        if (v.length >= 2 && v.first() == '\'') {
            val end = v.lastIndexOf('\'')
            if (end > 0) return v.substring(1, end)
        }
        val hash = v.indexOf(" #")
        return (if (hash >= 0) v.substring(0, hash) else v).trim()
    }

    private fun unescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                    '"' -> sb.append('"'); '\\' -> sb.append('\\')
                    else -> sb.append(c).append(n)
                }
                i += 2
            } else { sb.append(c); i++ }
        }
        return sb.toString()
    }
}

/** Serves `{{NAME}}` from an in-memory map (e.g. a parsed `.env` file). */
class MapSource(private val values: Map<String, String>) : ExternalVariableSource {
    override fun lookup(name: String): String? = values[name]
    override fun handles(name: String): Boolean = name in values
}
