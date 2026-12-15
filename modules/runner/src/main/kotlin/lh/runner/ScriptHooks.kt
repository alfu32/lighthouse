package lh.runner

import lh.storage.ScriptSource
import lh.vars.Scope

enum class ScriptPhase { PRE_REQUEST, POST_RESPONSE, TESTS }

data class ScriptRequestView(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: String?,
)

data class ScriptResponseView(
    val status: Int,
    val statusText: String,
    val headers: List<Pair<String, String>>,
    val body: String,
    val timeMs: Long,
)

/** Everything a script phase can see (FR-JS-01/02). Scope maps hold the values visible *before* the phase runs. */
data class ScriptCall(
    val phase: ScriptPhase,
    val requestName: String,
    val requestPath: String,
    val request: ScriptRequestView,
    val response: ScriptResponseView?,
    val scopes: Map<Scope, Map<String, String>>,
    val scripts: List<ScriptSource>,
    val iteration: Int,
    val iterationCount: Int,
    val timeoutMs: Long? = null,
    val environmentName: String = "",
    /** Collection root; relative `require('./x.js')` resolves inside it. Null disables relative requires. */
    val collectionRoot: java.nio.file.Path? = null,
    /** Backs `bru.runRequest(path)`: runs another request of the collection (without its scripts) and returns the response. */
    val runRequest: (suspend (String) -> ScriptResponseView)? = null,
)

/** A variable mutation made by a script; [value] null means unset. */
data class VarUpdate(val scope: Scope, val name: String, val value: String?)

data class ScriptTest(val name: String, val passed: Boolean, val message: String? = null)

/**
 * Result of one script phase. Pre-request scripts may rewrite the outgoing request ([headers] with null = remove,
 * [url], [body]); any script may mutate variables, ask to skip ([skip]) or redirect flow ([nextRequestSet]/[nextRequest]).
 */
data class ScriptOutcome(
    val tests: List<ScriptTest> = emptyList(),
    val updates: List<VarUpdate> = emptyList(),
    val console: List<String> = emptyList(),
    val nextRequestSet: Boolean = false,
    val nextRequest: String? = null,
    val skip: Boolean = false,
    val headers: Map<String, String?> = emptyMap(),
    val method: String? = null,
    val url: String? = null,
    val body: String? = null,
    /** Set when a script threw; the runner turns it into a request error. */
    val error: String? = null,
) {
    companion object { val EMPTY = ScriptOutcome() }
}

/** Script integration point of the runner. The default implementation is [ScriptSessionHooks]. */
interface ScriptHooks {
    suspend fun run(call: ScriptCall): ScriptOutcome
}

/** No scripting available (or collection not trusted). Scripts are reported as skipped by the runner. */
object NoScriptHooks : ScriptHooks {
    override suspend fun run(call: ScriptCall): ScriptOutcome = ScriptOutcome.EMPTY
}
