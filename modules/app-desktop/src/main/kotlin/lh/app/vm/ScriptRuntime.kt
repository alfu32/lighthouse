package lh.app.vm

import lh.exec.ProtocolEngine
import lh.model.Environment
import lh.model.KeyValue
import lh.runner.EngineHttpBridge
import lh.runner.NoScriptHooks
import lh.runner.ScriptCall
import lh.runner.ScriptHooks
import lh.runner.ScriptOutcome
import lh.runner.ScriptSessionHooks
import lh.script.ScriptEngine
import lh.script.quickjs.QuickJsScriptEngine
import lh.storage.CollectionConfig
import lh.vars.Scope

/**
 * The scripting side of the desktop app: a lazily created QuickJS engine (native library loaded through the FFM API) and the
 * runner's [ScriptSessionHooks]. When the native library cannot be loaded, scripts are reported as unavailable instead of crashing.
 */
class ScriptRuntime(
    private val http: () -> ProtocolEngine,
    private val factory: () -> ScriptEngine = { QuickJsScriptEngine(poolSize = 1) },
    /** The user's global script libraries; null: none. */
    private val globalLibraries: java.nio.file.Path? = null,
) : AutoCloseable {
    private var engine: ScriptEngine? = null
    @Volatile var unavailableReason: String? = null
        private set
    private var tried = false

    @Synchronized fun engine(): ScriptEngine? {
        if (!tried) {
            tried = true
            try { engine = factory() } catch (t: Throwable) { unavailableReason = "Script engine unavailable: ${t.message ?: t.javaClass.simpleName}" }
        }
        return engine
    }

    val available: Boolean get() = engine() != null

    fun hooks(sink: (ScriptCall, ScriptOutcome) -> Unit = { _, _ -> }): ScriptHooks {
        val e = engine() ?: return NoScriptHooks
        val inner = ScriptSessionHooks(e, EngineHttpBridge(http()), globalLibraries = globalLibraries)
        return object : ScriptHooks {
            override suspend fun run(call: ScriptCall): ScriptOutcome = inner.run(call).also { sink(call, it) }
        }
    }

    override fun close() { (engine as? AutoCloseable)?.close(); engine = null }
}

/** A runtime value with where it came from and when it was set. */
data class RuntimeEntry(val value: String, val origin: String, val at: Long)

/**
 * Variables that exist only while the app is open: the RUNTIME scope (set by scripts, negotiation sessions and by hand) and the
 * script overlays on the environment and the collection (`pm.environment.set`, `bru.setEnvVar`, ...). The runner keeps its scopes per
 * run, so the desktop app carries them over to the next Send here (Postman semantics). None of this is written to disk.
 *
 * GLOBAL is different: globals are saved ([Globals]); a script that sets one changes the saved value when [persistGlobals] says so.
 */
class SessionVars(
    val globalStore: Globals = Globals(null),
    private val persistGlobals: () -> Boolean = { true },
    private val clock: () -> Long = System::currentTimeMillis,
) {
    /** Called after memory-only variables or globals changed (the Variables tab and the editors re-evaluate). */
    @Volatile var onChange: () -> Unit = {}
    private val lock = Any()
    private val runtime = LinkedHashMap<String, RuntimeEntry>()
    private val environment = HashMap<String, LinkedHashMap<String, String?>>()
    private val collection = HashMap<String, LinkedHashMap<String, String?>>()

    private fun envKey(root: String, env: String?) = "$root\u0000${env.orEmpty()}"

    private fun setRuntime(name: String, value: String?, origin: String) {
        if (value == null) runtime.remove(name) else runtime[name] = RuntimeEntry(value, origin, clock())
    }

    fun record(root: String, env: String?, call: ScriptCall, outcome: ScriptOutcome) {
        val origin = "${call.phase.name.lowercase().replace('_', '-')} script of ${call.requestName}"
        synchronized(lock) {
            outcome.updates.forEach { u ->
                when (u.scope) {
                    Scope.RUNTIME -> setRuntime(u.name, u.value, origin)
                    Scope.ENVIRONMENT -> environment.getOrPut(envKey(root, env)) { LinkedHashMap() }[u.name] = u.value
                    Scope.COLLECTION -> collection.getOrPut(root) { LinkedHashMap() }[u.name] = u.value
                    else -> Unit
                }
            }
        }
        outcome.updates.filter { it.scope == Scope.GLOBAL }.forEach { globalStore.scriptSet(it.name, it.value, persistGlobals()) }
        if (outcome.updates.isNotEmpty()) onChange()
    }

    /** Variables a negotiation session exports (`x-session-export-<name>` summary headers) become runtime variables, as in `lh run`. */
    fun recordSessionExports(headers: List<Pair<String, String>>) = synchronized(lock) {
        headers.forEach { (k, v) -> if (k.startsWith("x-session-export-")) setRuntime(k.removePrefix("x-session-export-"), v, "session export") }
    }

    /** Sets runtime variables directly (a designer run's exported variables). */
    fun putRuntime(values: Map<String, String>, origin: String = "designer run") = synchronized(lock) { values.forEach { (k, v) -> setRuntime(k, v, origin) } }

    fun globals(): Map<String, String> = globalStore.values()
    fun secretGlobalNames(): Set<String> = globalStore.secretNames()
    fun runtime(): Map<String, String> = synchronized(lock) { runtime.mapValues { it.value.value } }
    fun runtimeEntries(): Map<String, RuntimeEntry> = synchronized(lock) { LinkedHashMap(runtime) }

    fun removeRuntime(name: String) = synchronized(lock) { runtime.remove(name); Unit }
    fun clearRuntime() = synchronized(lock) { runtime.clear() }

    /** The Variables tab replaced the runtime table: unchanged values keep their origin, new or edited ones are marked as edited by hand. */
    fun replaceRuntime(rows: List<KeyValue>) = synchronized(lock) {
        val old = LinkedHashMap(runtime)
        runtime.clear()
        rows.filter { it.enabled }.forEach { r ->
            val prev = old[r.key]
            runtime[r.key] = if (prev != null && prev.value == r.value) prev else RuntimeEntry(r.value, "edited in the Variables tab", clock())
        }
    }

    fun overlay(env: Environment?, root: String, name: String?): Environment? = synchronized(lock) {
        val o = environment[envKey(root, name)] ?: return env
        val base = env ?: Environment(name ?: "")
        val vars = base.vars.toMutableList()
        o.forEach { (k, v) ->
            val i = vars.indexOfFirst { it.key == k }
            if (v == null) { if (i >= 0) vars.removeAt(i) } else if (i >= 0) vars[i] = vars[i].copy(value = v) else vars += KeyValue(k, v)
        }
        base.copy(vars = vars)
    }

    fun overlay(config: CollectionConfig, root: String): CollectionConfig = synchronized(lock) {
        val o = collection[root] ?: return config
        val vars = config.vars.toMutableList()
        o.forEach { (k, v) ->
            val i = vars.indexOfFirst { it.key == k }
            if (v == null) { if (i >= 0) vars.removeAt(i) } else if (i >= 0) vars[i] = vars[i].copy(value = v) else vars += KeyValue(k, v)
        }
        config.copy(vars = vars)
    }

    /** Sets a global (saved) or runtime variable by hand (the variable popover, the Variables tab); returns an error message for a global that could not be saved. */
    fun put(scope: Scope, name: String, value: String, origin: String = "set by hand"): String? = when (scope) {
        Scope.GLOBAL -> globalStore.upsert(name, value)
        Scope.RUNTIME -> { synchronized(lock) { setRuntime(name, value, origin) }; null }
        else -> null
    }

    /** True when a script changed [name] of the environment [env] (the file value is shadowed by the session value). */
    fun environmentOverlaid(root: String, env: String?, name: String): Boolean = synchronized(lock) { environment[envKey(root, env)]?.containsKey(name) == true }
    fun collectionOverlaid(root: String, name: String): Boolean = synchronized(lock) { collection[root]?.containsKey(name) == true }

    /** Drops what scripts changed for [name], so a value saved to the file shows through. */
    fun forgetEnvironment(root: String, env: String?, name: String) = synchronized(lock) { environment[envKey(root, env)]?.remove(name); Unit }
    fun forgetCollection(root: String, name: String) = synchronized(lock) { collection[root]?.remove(name); Unit }

    /** Forgets everything that only lives in memory (runtime and the script overlays); saved globals stay. */
    fun clear() = synchronized(lock) { runtime.clear(); environment.clear(); collection.clear() }

    /** Everything that is in memory only, for the "session variables" view. */
    fun snapshot(): Map<String, Map<String, String>> = synchronized(lock) {
        buildMap {
            if (runtime.isNotEmpty()) put("runtime", runtime())
            environment.forEach { (k, v) -> put("environment ${k.substringAfter('\u0000').ifEmpty { "(none)" }}", v.filterValues { it != null }.mapValues { it.value!! }) }
            collection.forEach { (k, v) -> put("collection ${k.substringAfterLast('/')}", v.filterValues { it != null }.mapValues { it.value!! }) }
        }
    }
}
