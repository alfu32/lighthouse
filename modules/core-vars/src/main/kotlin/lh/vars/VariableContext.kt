package lh.vars

import lh.model.Environment
import lh.model.KeyValue

/**
 * Layered variable store. Later scopes (higher [Scope] ordinal) shadow earlier ones.
 * Thread-safe; one instance per run (no global mutable state).
 */
class VariableContext(
    val external: List<ExternalVariableSource> = emptyList(),
    val dynamic: DynamicVariables = DynamicVariables(),
) {
    private val scopes: Map<Scope, MutableMap<String, Variable>> =
        Scope.entries.associateWith { java.util.concurrent.ConcurrentHashMap<String, Variable>() }

    fun set(scope: Scope, name: String, value: String, secret: Boolean = false): VariableContext {
        scopes.getValue(scope)[name] = Variable(name, value, scope, secret)
        return this
    }

    fun setAll(scope: Scope, vars: Iterable<KeyValue>): VariableContext {
        vars.forEach { if (it.enabled) set(scope, it.key, it.value, it.secret) }
        return this
    }

    fun setAll(scope: Scope, vars: Map<String, String>): VariableContext {
        vars.forEach { (k, v) -> set(scope, k, v) }
        return this
    }

    fun loadEnvironment(environment: Environment): VariableContext = setAll(Scope.ENVIRONMENT, environment.vars)

    fun unset(scope: Scope, name: String) { scopes.getValue(scope).remove(name) }

    fun clear(scope: Scope) { scopes.getValue(scope).clear() }

    fun get(scope: Scope, name: String): Variable? = scopes.getValue(scope)[name]

    /** Highest-precedence definition of [name], or null. */
    fun resolve(name: String): Variable? {
        for (scope in Scope.entries.asReversed()) scopes.getValue(scope)[name]?.let { return it }
        return null
    }

    /** Every definition of [name], highest precedence first: the first is the winner, the rest are what it shadows. */
    fun definitions(name: String): List<Variable> = Scope.entries.asReversed().mapNotNull { scopes.getValue(it)[name] }

    /** Resolves [name] including dynamic (`$guid`) and external (`process.env.X`) sources. */
    fun lookup(name: String): Variable? {
        resolve(name)?.let { return it }
        if (name.startsWith("$")) dynamic.value(name)?.let { return Variable(name, it, Scope.RUNTIME) }
        for (source in external) source.lookup(name)?.let { return Variable(name, it, Scope.GLOBAL) }
        return null
    }

    /** Flattened view: every defined name with its winning value. */
    fun snapshot(): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        for (scope in Scope.entries) scopes.getValue(scope).forEach { (k, v) -> out[k] = v.value }
        return out
    }

    /** Values of all variables flagged secret (for redaction). */
    fun secretValues(): Set<String> =
        scopes.values.flatMap { it.values }.filter { it.secret && it.value.isNotEmpty() }.map { it.value }.toSet()

    /** Every defined variable name (all scopes). */
    fun names(): Set<String> = scopes.values.flatMapTo(LinkedHashSet()) { it.keys }

    /**
     * One-shot, per-call interpolation (every call re-expands, dynamic variables are re-generated). For a request run use
     * [freeze] and interpolate every field against the same [ResolvedVariables] instead.
     */
    fun interpolate(text: String): InterpolationResult = Interpolator(this).interpolate(text)

    /**
     * The EAGER evaluation (FR-ENV-13): expands every variable value once, against this (final, precedence-resolved)
     * context, memoized and in dependency order, with cycle detection. See [ResolvedVariables].
     */
    fun freeze(): ResolvedVariables = ResolvedVariables(this)

    /** Copy with the same definitions; mutations are independent (per-iteration isolation). */
    fun copy(): VariableContext {
        val c = VariableContext(external, dynamic)
        for ((scope, map) in scopes) c.scopes.getValue(scope).putAll(map)
        return c
    }
}
