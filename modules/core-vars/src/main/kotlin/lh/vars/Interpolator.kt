package lh.vars

data class InterpolationResult(
    val text: String,
    /** Names that could not be resolved; their `{{name}}` text is preserved in [text]. */
    val unresolved: Set<String> = emptySet(),
    /** Names of secret variables that were substituted (so callers can mask the output). */
    val secretsUsed: Set<String> = emptySet(),
    /** Names that were part of a reference cycle or exceeded the depth limit. */
    val cyclic: Set<String> = emptySet(),
) {
    val complete: Boolean get() = unresolved.isEmpty() && cyclic.isEmpty()
}

/**
 * `{{name}}` interpolation (FR-ENV-01).
 *
 * - `{{ name }}` trims whitespace; names may contain dots/dashes (`{{user.id}}`), and `$dynamic` names.
 * - Nested references are supported in names (`{{ {{a}}_id }}`) and in values (a value may contain `{{other}}`).
 * - Unresolved variables are left verbatim; cycles are detected and left verbatim.
 */
class Interpolator(private val context: VariableContext, private val maxDepth: Int = 16) {

    fun interpolate(text: String): InterpolationResult {
        val unresolved = linkedSetOf<String>()
        val secrets = linkedSetOf<String>()
        val cyclic = linkedSetOf<String>()
        val out = render(text, emptyList(), unresolved, secrets, cyclic)
        return InterpolationResult(out, unresolved, secrets, cyclic)
    }

    private fun render(
        text: String,
        stack: List<String>,
        unresolved: MutableSet<String>,
        secrets: MutableSet<String>,
        cyclic: MutableSet<String>,
    ): String {
        if (!text.contains("{{")) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val open = text.indexOf("{{", i)
            if (open < 0) { sb.append(text, i, text.length); break }
            sb.append(text, i, open)
            val close = matchingClose(text, open)
            if (close < 0) { sb.append(text, open, text.length); break }
            val renderedInner = render(text.substring(open + 2, close), stack, unresolved, secrets, cyclic)
            val name = renderedInner.trim()
            sb.append(resolveName(name, stack, unresolved, secrets, cyclic) ?: "{{$renderedInner}}")
            i = close + 2
        }
        return sb.toString()
    }

    private fun resolveName(
        name: String,
        stack: List<String>,
        unresolved: MutableSet<String>,
        secrets: MutableSet<String>,
        cyclic: MutableSet<String>,
    ): String? {
        if (name.isEmpty()) return null
        if (name in stack || stack.size >= maxDepth) { cyclic += name; return null }
        val variable = context.lookup(name)
        if (variable == null) { unresolved += name; return null }
        if (variable.secret) secrets += name
        return render(variable.value, stack + name, unresolved, secrets, cyclic)
    }

    /** Index of the `}}` that closes the `{{` at [open], honoring nesting; -1 when unbalanced. */
    private fun matchingClose(text: String, open: Int): Int {
        var depth = 0
        var i = open
        while (i < text.length - 1) {
            if (text[i] == '{' && text[i + 1] == '{') { depth++; i += 2; continue }
            if (text[i] == '}' && text[i + 1] == '}') {
                depth--
                if (depth == 0) return i
                i += 2
                continue
            }
            i++
        }
        return -1
    }
}
