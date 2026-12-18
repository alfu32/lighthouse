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

/**
 * One line a script wrote with `console.*`, tagged with where it came from. The runner reports it as the text of an `ExecEvent.Log`
 * of level `console`: `post-response (request) [warn] text` (the level is left out for `console.log`; the part in parentheses is the
 * script's origin: `collection`, a folder path or `request`). Reports keep that text; [display] is how the desktop and `lh run` show it.
 */
object ConsoleLine {
    val LEVELS = setOf("log", "info", "warn", "error", "debug")
    private val PHASES = listOf("pre-request", "post-response", "tests")
    private val FORMAT = Regex("^(${PHASES.joinToString("|")}) \\((.*?)\\) (?:\\[(info|warn|error|debug)] )?(.*)$", RegexOption.DOT_MATCHES_ALL)

    class Parsed(val phase: String, val origin: String, val level: String, val message: String)

    /** [raw] is what the script engine collected: `text` for `console.log`, `[level] text` for the others. */
    fun format(phase: String, origin: String, raw: String): String = "$phase ($origin) $raw"

    fun parse(text: String): Parsed? = FORMAT.matchEntire(text)?.let { Parsed(it.groupValues[1], it.groupValues[2], it.groupValues[3].ifEmpty { "log" }, it.groupValues[4]) }

    /** `console.warn [post-response · request] text`; null when [text] is not a script console line. Lines after the first are indented by [indent]. */
    fun display(text: String, indent: String = "  "): String? = parse(text)?.let { "console.${it.level} [${it.phase} · ${it.origin}] ${it.message.replace("\n", "\n$indent")}" }
}
