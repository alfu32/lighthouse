package lh.script

/** Limits enforced per script execution (FR-JS-07). */
data class ScriptLimits(val timeoutMs: Long = 30_000, val heapBytes: Long = 128L shl 20, val stackBytes: Long = 1L shl 20)

/** Values cross the host/JS boundary as JSON strings only (ADR-007). */
data class ScriptInput(val source: String, val name: String, val bindingsJson: String = "{}", val limits: ScriptLimits = ScriptLimits())

data class ScriptResult(val ok: Boolean, val resultJson: String? = null, val errorMessage: String? = null, val stack: String? = null, val console: List<String> = emptyList())

/** Host function exposed to scripts, JSON in → JSON out; may suspend (async promise on the JS side). */
fun interface HostFunction { suspend fun call(argsJson: String): String }

/** Engine facade the runner and mock engine code against; implemented by `script-quickjs`. */
interface ScriptEngine : AutoCloseable {
    fun registerHostFunction(name: String, fn: HostFunction)
    suspend fun run(input: ScriptInput): ScriptResult
}
