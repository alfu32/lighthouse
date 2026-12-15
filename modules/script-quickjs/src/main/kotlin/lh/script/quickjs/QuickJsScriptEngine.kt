package lh.script.quickjs

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import lh.script.HostFunction
import lh.script.ScriptEngine
import lh.script.ScriptInput
import lh.script.ScriptResult

/**
 * [ScriptEngine] over QuickJS-NG (`libqjs`) via FFM. A pool of [poolSize] workers, each one thread
 * and one JSRuntime; every run gets a fresh JSContext, so no state leaks between scripts.
 *
 * Values cross the boundary as JSON only (ADR-007). Host functions are exposed to scripts as
 * promise-returning functions: `await a.b.fn(x, y)` calls `HostFunction.call("[x,y]")` and the
 * returned JSON text becomes the resolved value (empty string = `undefined`).
 */
class QuickJsScriptEngine(poolSize: Int = 1) : ScriptEngine {
    init {
        require(poolSize in 1..256) { "poolSize must be in 1..256" }
        Qjs.library // fail fast, on the caller thread, with the loader's diagnostics
    }

    private val hostFns = ConcurrentHashMap<String, HostFunction>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val workers = List(poolSize) { Worker(scope).start() }
    private val idle = Channel<Worker>(Channel.UNLIMITED).also { ch -> workers.forEach { ch.trySend(it) } }

    override fun registerHostFunction(name: String, fn: HostFunction) {
        require(NAME.matches(name)) { "invalid host function name '$name' (use dotted identifiers)" }
        require(name.split('.').none { it in FORBIDDEN }) { "forbidden segment in host function name '$name'" }
        hostFns[name] = fn
    }

    override suspend fun run(input: ScriptInput): ScriptResult {
        val worker = idle.receive()
        val req = RunRequest(input, hostFns.toMap(), CompletableDeferred())
        worker.submit(req)
        try {
            return req.deferred.await()
        } catch (e: CancellationException) {
            req.cancelled.set(true) // interrupts a running script promptly
            throw e
        } finally {
            idle.trySend(worker)
        }
    }

    override fun close() {
        idle.close()
        scope.cancel()
        workers.forEach { it.shutdown() }
    }

    companion object {
        private val NAME = Regex("""[A-Za-z_$][A-Za-z0-9_$]*(\.[A-Za-z_$][A-Za-z0-9_$]*)*""")
        private val FORBIDDEN = setOf("__proto__", "constructor", "prototype")

        /** True when the bundled libqjs for this platform is on the classpath. */
        fun isAvailable(): Boolean = Qjs.available

        /** Doctor integration (FR-RUN-11). */
        fun doctor() = lh.nativebridge.NativeDoctor.run(expectedLibraries = listOf(Qjs.libraryName))
    }
}
