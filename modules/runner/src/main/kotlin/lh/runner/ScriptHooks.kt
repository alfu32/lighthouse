package lh.runner

import lh.storage.ScriptSource
import lh.vars.Scope

enum class ScriptPhase { PRE_REQUEST, POST_RESPONSE, TESTS }

data class ScriptRequestView(
    val method: String,
    val url: String,
    val headers: List<Pair<String, String>>,
    val body: String?,
    /** The last network exchange of the send as it went on the wire (engine-added headers and cookies included, secrets masked); post-response phases only. */
    val sent: ScriptSentView? = null,
)

data class ScriptSentView(val method: String, val url: String, val httpVersion: String, val headers: List<Pair<String, String>>, val body: String? = null)

data class ScriptResponseView(
    val status: Int,
    val statusText: String,
    val headers: List<Pair<String, String>>,
    val body: String,
    val timeMs: Long,
    /** Frames received on a streaming protocol, in order. Feeds the `message-count` assertion; empty for request/response protocols. */
    val messages: List<String> = emptyList(),
    /** Every frame of a streaming exchange (both directions) with its metadata: `response.frames` in scripts. */
    val frames: List<lh.script.api.FrameView> = emptyList(),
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
    /** What the scripts' `variables` API needs beyond the scope maps (FR-JS-14). */
    val vars: ScriptVars = ScriptVars(),
    /** Trust policy of the request being run: requests sent by its scripts (`lh.sendRequest`, `fetch`) use it. Null: the bridge's own. */
    val tls: lh.model.TlsPolicy? = null,
    /** Set when the scripts run to answer a tool call of an `ai` conversation (`lh.ai.onToolCall`); their other effects are discarded. */
    val aiToolCall: ScriptToolCall? = null,
)

/** A tool call the model made: [argumentsJson] is the model's argument text as sent. */
data class ScriptToolCall(val id: String, val name: String, val argumentsJson: String)

/**
 * Context for the scripts' `variables` API: which names are secret, where each scope comes from (`variables.where()`), the
 * dynamic-variable generator pinned for this request execution, and the (side-effect free) external-reference probe plus the
 * asynchronous lookup behind `variables.resolve()` (`kp:` secrets, `.env`, `process.env`).
 */
class ScriptVars(
    val secretNames: Set<String> = emptySet(),
    val origins: Map<Scope, String> = emptyMap(),
    /** Per-variable origins for scopes that merge several definitions (folder variables: the defining folder). */
    val nameOrigins: Map<Scope, Map<String, String>> = emptyMap(),
    val dynamic: ((String) -> String?)? = null,
    val handlesExternal: (String) -> Boolean = { false },
    val lookupExternal: (suspend (String) -> String?)? = null,
)

/**
 * A variable mutation made by a script; [value] null means unset. [name] is the absolute (dotted) accessor, objects are
 * flattened to their leaves. [scope] may be FOLDER or REQUEST: those last for this run only and are never written to files.
 */
data class VarUpdate(val scope: Scope, val name: String, val value: String?, val secret: Boolean = false)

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
    /** Result of `lh.ai.onToolCall` ([toolFailed]: the handler threw); null when no handler answered. */
    val toolResult: String? = null,
    val toolFailed: Boolean = false,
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
