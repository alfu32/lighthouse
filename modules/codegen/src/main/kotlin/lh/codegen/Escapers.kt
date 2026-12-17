package lh.codegen

/**
 * String escapers shared by the snippet and project templates: `{{#dq}}text{{/dq}}` and friends. The context of every
 * generator gets the same set, so a template can quote a value for its language without code.
 */
internal object Escapers {
    fun dq(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
    fun kt(s: String) = dq(s).replace("$", "\\$")
    fun sq(s: String) = s.replace("\\", "\\\\").replace("'", "\\'").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
    fun php(s: String) = s.replace("\\", "\\\\").replace("'", "\\'")
    fun sh(s: String) = s.replace("'", "'\\''")
    fun ps(s: String) = s.replace(Regex("['\u2018\u2019\u201A\u201B]")) { m -> m.value + m.value }
    fun dart(s: String) = s.replace("\\", "\\\\").replace("'", "\\'").replace("$", "\\$").replace("\n", "\\n").replace("\r", "\\r").replace("\t", "\\t")
    fun ex(s: String) = dq(s).replace("#{", "\\#{")
    /** Terraform/HCL "...": template sequences are escaped. */
    fun hcl(s: String) = dq(s).replace("\${", "\$\${").replace("%{", "%%{")
    fun xml(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;").replace("'", "&apos;")
    fun raw(s: String) = s.replace("`", "` + \"`\" + `")
    /** Rust `"..."` and Go `"..."` need no `$` handling; C# `"..."` is [dq] too. */
    fun rs(s: String) = dq(s)

    // ---- string literal bodies for the SQL snippets: every target language, quotes NOT included ---------------------------------
    // Each one makes the text safe inside a single regular (non-raw, non-interpolated) literal of its language: the quote, the backslash,
    // the interpolation introducers of that language, control characters and the characters that end a line in that language.

    private inline fun lit(s: String, special: (Char) -> String?): String {
        val sb = StringBuilder(s.length + 8)
        for (c in s) sb.append(special(c) ?: c.toString())
        return sb.toString()
    }
    private fun common(c: Char): String? = when (c) { '\\' -> "\\\\"; '\n' -> "\\n"; '\r' -> "\\r"; '\t' -> "\\t"; else -> null }
    private fun hex2(c: Char) = "\\x%02x".format(c.code)
    private fun u4(c: Char) = "\\u%04x".format(c.code)
    private fun isCtl(c: Char) = c < ' ' || c == '\u007f'

    fun java(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; c == '\b' -> "\\b"; c == '\u000c' -> "\\f"; isCtl(c) -> "\\%03o".format(c.code); else -> null } }
    fun kotlin(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; c == '$' -> "\\$"; isCtl(c) -> u4(c); else -> null } }
    fun scala(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; isCtl(c) -> u4(c); else -> null } }
    fun py(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; isCtl(c) -> hex2(c); else -> null } }
    fun js(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; c == '\u2028' || c == '\u2029' -> u4(c); isCtl(c) -> hex2(c); else -> null } }
    fun cs(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; c == '\u0000' -> "\\0"; c == '\u0085' || c == '\u2028' || c == '\u2029' || isCtl(c) -> u4(c); else -> null } }
    fun go(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; isCtl(c) -> hex2(c); else -> null } }
    fun rust(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; c == '\u0000' -> "\\0"; isCtl(c) -> hex2(c); else -> null } }
    /** PHP "...": `$` (and so `{$`) never starts an interpolation. */
    fun phpDq(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; c == '$' -> "\\$"; isCtl(c) -> hex2(c); else -> null } }
    /** Ruby "...": `#{`, `#$` and `#@` never start an interpolation. */
    fun ruby(s: String) = lit(s) { c -> common(c) ?: when { c == '"' -> "\\\""; c == '#' -> "\\#"; isCtl(c) -> hex2(c); else -> null } }
    /** A POSIX '...' string (NUL cannot be in a shell word and is dropped). */
    fun shq(s: String) = s.replace("\u0000", "").replace("'", "'\\''")
    /** A SQL '...' literal body: quotes doubled (used by the command-line clients that have no bind API). */
    fun sqlq(s: String) = s.replace("\u0000", "").replace("'", "''")
    /** A psql backslash-command argument in '...': C-like escapes are interpreted there. */
    fun psqlArg(s: String) = lit(s) { c -> when { c == '\\' -> "\\\\"; c == '\'' -> "''"; c == '\n' -> "\\n"; c == '\r' -> "\\r"; c == '\t' -> "\\t"; c == '\u0000' -> ""; isCtl(c) -> "\\x%02x".format(c.code); else -> null } }

    private val byName: Map<String, (String) -> String> = mapOf(
        "dq" to ::dq, "java" to ::java, "kotlin" to ::kotlin, "scala" to ::scala, "py" to ::py, "js" to ::js, "cs" to ::cs, "go" to ::go, "rust" to ::rust,
        "php" to ::phpDq, "ruby" to ::ruby, "sh" to ::shq, "sql" to ::sqlq, "psql" to ::psqlArg,
    )
    fun named(name: String): (String) -> String = byName[name] ?: throw GenerationException("unknown escaper '$name' (known: ${byName.keys.joinToString()})")

    fun install(ctx: MutableMap<String, Any?>) {
        for ((n, f) in byName) ctx.putIfAbsent("esc_$n", lambda(f))   // {{#esc_py}}...{{/esc_py}}: the body of a regular string literal of that language
        ctx["dq"] = lambda(::dq)                 // "..." for Java, Go, C#, Rust, Swift, JS, Python
        ctx["kt"] = lambda(::kt)
        ctx["sq"] = lambda(::sq)                 // JS/Python/Ruby '...'
        ctx["php"] = lambda(::php)               // PHP '...' keeps real newlines
        ctx["sh"] = lambda(::sh)                 // POSIX '...'
        ctx["ps"] = lambda(::ps)                 // PowerShell also reads the typographic quotes as quote characters
        ctx["dart"] = lambda(::dart)             // Dart '...'
        ctx["ex"] = lambda(::ex)                 // Elixir "...": no interpolation
        ctx["hcl"] = lambda(::hcl)               // Terraform "..."
        ctx["xml"] = lambda(::xml)               // XML text and attribute values (JMeter .jmx)
        ctx["raw"] = lambda(::raw)               // JS/Go `...`
    }
}
