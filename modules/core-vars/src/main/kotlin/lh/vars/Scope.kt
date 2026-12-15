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

    /**
     * Cheap, side-effect free test whether [name] belongs to this source (e.g. the `kp:` prefix). It must NOT touch a vault or
     * the keystore. The evaluation model uses it to defer such references until a request actually uses them, and to tell
     * "an external reference" from "a variable that is missing". The default is the safe answer: "maybe".
     */
    fun handles(name: String): Boolean = true
}

/** Exposes OS environment variables as `process.env.NAME`. Must be enabled explicitly per collection. */
class ProcessEnvSource(private val env: Map<String, String> = System.getenv()) : ExternalVariableSource {
    override fun lookup(name: String): String? =
        if (name.startsWith(PREFIX)) env[name.removePrefix(PREFIX)] else null

    override fun handles(name: String): Boolean = name.startsWith(PREFIX)

    companion object { const val PREFIX = "process.env." }
}
