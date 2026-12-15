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

    fun install(ctx: MutableMap<String, Any?>) {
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
