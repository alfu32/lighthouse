package lh.vars

import lh.model.KeyValue

/**
 * THE one place where a [VariableContext] is assembled from the scope layers (FR-ENV-01). The runner, the desktop request
 * preparer, the editors' highlighting and the CLI all go through [build], so "which variables exist for this request" can
 * never differ between sending and looking at a request.
 *
 * Precedence, lowest to highest (see [Scope]): global, collection, environment, folder, request, runtime, iteration data.
 * Disabled rows (`enabled = false`) never define a variable.
 */
object VariableStack {
    fun build(
        globals: Map<String, String> = emptyMap(),
        collection: Iterable<KeyValue> = emptyList(),
        environment: Iterable<KeyValue> = emptyList(),
        folder: Iterable<KeyValue> = emptyList(),
        request: Iterable<KeyValue> = emptyList(),
        runtime: Map<String, String> = emptyMap(),
        iterationData: Map<String, String> = emptyMap(),
        /** Names to treat as secret in every scope that carries plain maps (globals, runtime, data). */
        secretNames: Set<String> = emptySet(),
        external: List<ExternalVariableSource> = emptyList(),
        dynamic: DynamicVariables = DynamicVariables(),
    ): VariableContext = VariableContext(external, dynamic).apply {
        fun plain(scope: Scope, m: Map<String, String>) = m.forEach { (k, v) -> set(scope, k, v, k in secretNames) }
        plain(Scope.GLOBAL, globals)
        setAll(Scope.COLLECTION, collection)
        setAll(Scope.ENVIRONMENT, environment)
        setAll(Scope.FOLDER, folder)
        setAll(Scope.REQUEST, request)
        plain(Scope.RUNTIME, runtime)
        plain(Scope.ITERATION_DATA, iterationData)
    }

    /** A plain map as rows, flagging [secretNames]. */
    fun rows(m: Map<String, String>, secretNames: Set<String> = emptySet()): List<KeyValue> =
        m.map { (k, v) -> KeyValue(k, v, true, k in secretNames) }
}
