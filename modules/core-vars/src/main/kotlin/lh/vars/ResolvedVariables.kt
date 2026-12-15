package lh.vars

/**
 * One variable after eager evaluation (FR-ENV-13).
 *
 * @property raw the value as written
 * @property value the value with every `{{ref}}` expanded; references that are DEFERRED (see [deferred]) are still
 *   `{{name}}` placeholders, and unresolved/cyclic references stay verbatim
 * @property unresolved names this variable (transitively) refers to that are defined nowhere: a diagnostic of the DEFINITION
 * @property cyclic names that are part of a reference cycle through this variable (or exceeded the depth limit)
 * @property secretsUsed secret variables whose values flow into [value] (including this one when it is secret itself)
 * @property deferred external references (`kp:...`, `process.env.X`) left as placeholders until something uses this value
 */
data class ResolvedVariable(
    val name: String,
    val raw: String,
    val value: String,
    val scope: Scope,
    val secret: Boolean = false,
    val unresolved: Set<String> = emptySet(),
    val cyclic: Set<String> = emptySet(),
    val secretsUsed: Set<String> = emptySet(),
    val deferred: Set<String> = emptySet(),
) {
    val ok: Boolean get() = unresolved.isEmpty() && cyclic.isEmpty()
}

/**
 * The frozen, eagerly evaluated view of a [VariableContext] (FR-ENV-13). Build it once per request run with
 * [VariableContext.freeze] and interpolate every field of that request through [interpolate].
 *
 * Semantics (the contract the UI, runner and docs rely on):
 * 1. Every variable's value is expanded exactly once, here, against the FINAL context: the winner of each name across all
 *    scopes. A collection variable `base={{host}}/api` therefore sees `host` from the environment (higher precedence), and a
 *    request-level override of `host` changes `base` too. Evaluation is NOT lexical by scope order.
 * 2. Dependencies are expanded first (memoized); cycles and the depth limit are detected, flagged on every member of the
 *    cycle and left verbatim.
 * 3. Dynamic variables (`{{$guid}}`, `{{$timestamp}}`, `{{$randomInt}}`...) are evaluated once per frozen view, so every use
 *    inside one request run sees the same value; a new run (a new [freeze]) generates new ones.
 * 4. Unresolved and cyclic references are diagnosed at the DEFINITION ([ResolvedVariable.unresolved] / `cyclic`) and again
 *    at each use ([InterpolationResult]).
 * 5. External sources (`{{kp:...}}`, `{{process.env.X}}`, `.env`) are DEFERRED: a variable that refers to one keeps a
 *    placeholder, and the source is only asked (memoized, verbatim, never re-expanded) when a used value contains it.
 *    Variables nobody uses never unlock a vault or touch the keystore.
 *
 * Thread-safe; the memo of external/dynamic lookups is guarded.
 */
class ResolvedVariables internal constructor(private val ctx: VariableContext, private val maxDepth: Int = 16) {

    private class Acc {
        val unresolved = linkedSetOf<String>()
        val cyclic = linkedSetOf<String>()
        val secrets = linkedSetOf<String>()
        val deferred = linkedSetOf<String>()
        fun merge(v: ResolvedVariable) { unresolved += v.unresolved; cyclic += v.cyclic; secrets += v.secretsUsed; deferred += v.deferred }
    }

    private val resolved = LinkedHashMap<String, ResolvedVariable>()
    private val dynamicMemo = HashMap<String, String?>()
    private val externalMemo = HashMap<String, String?>()
    private val lock = Any()

    // stack of the variables being expanded (cycle detection), with their accumulators
    private val stack = ArrayList<String>()
    private val accs = ArrayList<Acc>()

    init {
        for (name in ctx.names().sorted()) expandVariable(name)
    }

    /** Every defined variable, winners only, in a stable (name) order. */
    val variables: Map<String, ResolvedVariable> get() = resolved

    /** The winning, expanded definition of [name] (null when it is not a defined variable). */
    operator fun get(name: String): ResolvedVariable? = resolved[name]

    /** Variables with an unresolved or cyclic reference: what the UI flags at the definition site. */
    val broken: List<ResolvedVariable> get() = resolved.values.filter { !it.ok }

    /** Name -> expanded value of every variable (deferred references stay placeholders). */
    fun snapshot(): Map<String, String> = resolved.mapValues { it.value.value }

    /** Expanded values of the variables flagged secret (for redaction). Placeholder-bearing values are skipped. */
    fun secretValues(): Set<String> =
        resolved.values.filter { it.secret && it.value.isNotEmpty() && !it.value.contains("{{") }.map { it.value }.toSet()

    /** Like [VariableContext.lookup], but the value is expanded and dynamic values are the memoized ones. */
    fun lookup(name: String): Variable? {
        resolved[name]?.let { return Variable(name, it.value, it.scope, it.secret) }
        if (name.startsWith("$")) dynamicValue(name)?.let { return Variable(name, it, Scope.RUNTIME) }
        if (ctx.external.any { it.handles(name) }) externalValue(name)?.let { return Variable(name, it, Scope.GLOBAL) }
        return null
    }

    /** Interpolates [text] against the frozen values. Unresolved/cyclic references are left verbatim and reported. */
    fun interpolate(text: String): InterpolationResult {
        val acc = Acc()
        val out = synchronized(lock) { render(text, acc, deferExternals = false, nested = true) }
        return InterpolationResult(out, acc.unresolved, acc.secrets, acc.cyclic)
    }

    // ---- evaluation -----------------------------------------------------------------------------------------

    private fun expandVariable(name: String): ResolvedVariable? {
        resolved[name]?.let { return it }
        val def = ctx.resolve(name) ?: return null
        val acc = Acc()
        if (def.secret) acc.secrets += name
        stack += name; accs += acc
        val value = render(def.value, acc, deferExternals = true, nested = false)
        stack.removeAt(stack.size - 1); accs.removeAt(accs.size - 1)
        val rv = ResolvedVariable(name, def.value, value, def.scope, def.secret, acc.unresolved, acc.cyclic, acc.secrets, acc.deferred)
        resolved[name] = rv
        return rv
    }

    /**
     * @param deferExternals true while expanding a variable definition: external references stay placeholders.
     * @param nested true at a use site: scoped variables' deferred placeholders are resolved (memoized) right away.
     */
    private fun render(text: String, acc: Acc, deferExternals: Boolean, nested: Boolean): String {
        if (!text.contains("{{")) return text
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val open = text.indexOf("{{", i)
            if (open < 0) { sb.append(text, i, text.length); break }
            sb.append(text, i, open)
            val close = matchingClose(text, open)
            if (close < 0) { sb.append(text, open, text.length); break }
            val renderedInner = render(text.substring(open + 2, close), acc, deferExternals, nested)
            val name = renderedInner.trim()
            sb.append(reference(name, acc, deferExternals, nested) ?: "{{$renderedInner}}")
            i = close + 2
        }
        return sb.toString()
    }

    /** @return the replacement text, or null to keep `{{name}}` verbatim (already recorded in [acc]). */
    private fun reference(name: String, acc: Acc, deferExternals: Boolean, nested: Boolean): String? {
        if (name.isEmpty()) return null
        if (ctx.resolve(name) != null) {
            val at = stack.indexOf(name)
            if (at >= 0 || stack.size >= maxDepth) {
                // a cycle: every variable from the re-entered one to the top of the stack is part of it
                acc.cyclic += name
                if (at >= 0) for (k in at until accs.size) accs[k].cyclic += name else accs.lastOrNull()?.cyclic?.add(name)
                return null
            }
            val rv = expandVariable(name) ?: return null
            acc.merge(rv)
            return if (nested) resolveDeferred(rv.value, rv.deferred, acc) else rv.value
        }
        if (name.startsWith("$")) dynamicValue(name)?.let { return it }
        if (ctx.external.any { it.handles(name) }) {
            if (deferExternals) { acc.deferred += name; return "{{$name}}" }
            val v = externalValue(name)
            if (v == null) { acc.unresolved += name; return null }
            return v
        }
        acc.unresolved += name
        return null
    }

    /** Replaces the deferred `{{name}}` placeholders of a used value by the (memoized, verbatim) external values. */
    private fun resolveDeferred(value: String, deferred: Set<String>, acc: Acc): String {
        if (deferred.isEmpty()) return value
        var out = value
        for (n in deferred) {
            val placeholder = "{{$n}}"
            if (!out.contains(placeholder)) continue
            val v = externalValue(n)
            if (v == null) acc.unresolved += n else out = out.replace(placeholder, v)
        }
        return out
    }

    private fun dynamicValue(name: String): String? = synchronized(dynamicMemo) {
        if (!dynamicMemo.containsKey(name)) dynamicMemo[name] = ctx.dynamic.value(name)
        dynamicMemo[name]
    }

    private fun externalValue(name: String): String? = synchronized(externalMemo) {
        if (!externalMemo.containsKey(name)) externalMemo[name] = ctx.external.firstNotNullOfOrNull { it.lookup(name) }
        externalMemo[name]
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
