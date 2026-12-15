package lh.vars

/** Variable scopes, lowest precedence first (FR-ENV-01). The highest ordinal wins. */
enum class Scope(val label: String) {
    GLOBAL("global"),
    COLLECTION("collection"),
    ENVIRONMENT("environment"),
    FOLDER("folder"),
    REQUEST("request"),
    RUNTIME("runtime"),
    ITERATION_DATA("iteration data"),
}

/** A resolved variable and where it came from (used for hover, FR-ENV-05). */
data class Variable(val name: String, val value: String, val scope: Scope, val secret: Boolean = false)

/** Source of values outside the scope stack, e.g. `{{process.env.HOME}}` (FR-ENV-06, opt-in). */
fun interface ExternalVariableSource {
    /** @return value or null when [name] is not handled/known. */
    fun lookup(name: String): String?
}

/** Exposes OS environment variables as `process.env.NAME`. Must be enabled explicitly per collection. */
class ProcessEnvSource(private val env: Map<String, String> = System.getenv()) : ExternalVariableSource {
    override fun lookup(name: String): String? =
        if (name.startsWith(PREFIX)) env[name.removePrefix(PREFIX)] else null

    companion object { const val PREFIX = "process.env." }
}
