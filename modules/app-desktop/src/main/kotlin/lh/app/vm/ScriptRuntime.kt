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
class ScriptRuntime(private val http: () -> ProtocolEngine, private val factory: () -> ScriptEngine = { QuickJsScriptEngine(poolSize = 1) }) : AutoCloseable {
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
        val inner = ScriptSessionHooks(e, EngineHttpBridge(http()))
        return object : ScriptHooks {
            override suspend fun run(call: ScriptCall): ScriptOutcome = inner.run(call).also { sink(call, it) }
        }
    }

    override fun close() { (engine as? AutoCloseable)?.close(); engine = null }
}

/**
 * Variables that scripts set while the app is open (`pm.environment.set`, `bru.setVar`, `lh.globals.set`, ...). The runner keeps its
 * scopes per run, so the desktop app carries them over to the next Send here (Postman semantics). Never written to disk.
 */
class SessionVars {
    private val lock = Any()
    private val globals = LinkedHashMap<String, String?>()
    private val runtime = LinkedHashMap<String, String?>()
    private val environment = HashMap<String, LinkedHashMap<String, String?>>()
    private val collection = HashMap<String, LinkedHashMap<String, String?>>()

    private fun envKey(root: String, env: String?) = "$root\u0000${env.orEmpty()}"

    fun record(root: String, env: String?, call: ScriptCall, outcome: ScriptOutcome) = synchronized(lock) {
        outcome.updates.forEach { u ->
            when (u.scope) {
                Scope.GLOBAL -> globals[u.name] = u.value
                Scope.RUNTIME -> runtime[u.name] = u.value
                Scope.ENVIRONMENT -> environment.getOrPut(envKey(root, env)) { LinkedHashMap() }[u.name] = u.value
                Scope.COLLECTION -> collection.getOrPut(root) { LinkedHashMap() }[u.name] = u.value
                else -> Unit
            }
        }
    }

    /** Variables a negotiation session exports (`x-session-export-<name>` summary headers) become runtime variables, as in `lh run`. */
    fun recordSessionExports(headers: List<Pair<String, String>>) = synchronized(lock) {
        headers.forEach { (k, v) -> if (k.startsWith("x-session-export-")) runtime[k.removePrefix("x-session-export-")] = v }
    }

    /** Sets runtime variables directly (a designer run's exported variables). */
    fun putRuntime(values: Map<String, String>) = synchronized(lock) { runtime.putAll(values) }

    fun globals(): Map<String, String> = synchronized(lock) { globals.filterValues { it != null }.mapValues { it.value!! } }
    fun runtime(): Map<String, String> = synchronized(lock) { runtime.filterValues { it != null }.mapValues { it.value!! } }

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

    /** Sets a global or runtime variable by hand (the variable popover); other scopes live in files. */
    fun put(scope: Scope, name: String, value: String) = synchronized(lock) {
        when (scope) { Scope.GLOBAL -> globals[name] = value; Scope.RUNTIME -> runtime[name] = value; else -> Unit }
    }

    /** True when a script changed [name] of the environment [env] (the file value is shadowed by the session value). */
    fun environmentOverlaid(root: String, env: String?, name: String): Boolean = synchronized(lock) { environment[envKey(root, env)]?.containsKey(name) == true }
    fun collectionOverlaid(root: String, name: String): Boolean = synchronized(lock) { collection[root]?.containsKey(name) == true }

    /** Drops what scripts changed for [name], so a value saved to the file shows through. */
    fun forgetEnvironment(root: String, env: String?, name: String) = synchronized(lock) { environment[envKey(root, env)]?.remove(name); Unit }
    fun forgetCollection(root: String, name: String) = synchronized(lock) { collection[root]?.remove(name); Unit }

    fun clear() = synchronized(lock) { globals.clear(); runtime.clear(); environment.clear(); collection.clear() }

    /** Everything scripts changed, for the "session variables" view. */
    fun snapshot(): Map<String, Map<String, String>> = synchronized(lock) {
        buildMap {
            if (globals.isNotEmpty()) put("globals", globals().toMap())
            if (runtime.isNotEmpty()) put("runtime", runtime())
            environment.forEach { (k, v) -> put("environment ${k.substringAfter('\u0000').ifEmpty { "(none)" }}", v.filterValues { it != null }.mapValues { it.value!! }) }
            collection.forEach { (k, v) -> put("collection ${k.substringAfterLast('/')}", v.filterValues { it != null }.mapValues { it.value!! }) }
        }
    }
}
