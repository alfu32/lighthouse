package lh.script.api

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import lh.script.ScriptLimits

/** Which hook the script runs in (FR-JS-01). Request mutations are only meaningful in [PRE]. */
enum class ScriptPhase(val js: String) { PRE("pre"), POST("post"), TESTS("tests") }

/** Compatibility shims loaded on demand per collection setting (FR-JS-03). */
enum class Compat { PM, BRU }

@Serializable data class HeaderEntry(val key: String, val value: String, val disabled: Boolean = false)
@Serializable data class KeyValueEntry(val key: String, val value: String, val disabled: Boolean = false)

@Serializable
data class BodyView(
    val mode: String = "none",
    val raw: String? = null,
    val urlencoded: List<KeyValueEntry> = emptyList(),
    val formdata: List<KeyValueEntry> = emptyList(),
    val file: String? = null,
    val contentType: String? = null,
)

@Serializable
data class RequestView(
    val name: String = "",
    val method: String = "GET",
    val url: String = "",
    val headers: List<HeaderEntry> = emptyList(),
    val body: BodyView = BodyView(),
    val timeoutMs: Long? = null,
    val maxRedirects: Int? = null,
    /** Post-response phases: the last exchange as it went on the wire (`lh.request.sent`); null before sending. */
    val sent: SentView? = null,
)

/** The request of the final network exchange as sent: engine-added headers and cookies included, secrets masked. */
@Serializable
data class SentView(val method: String, val url: String, val httpVersion: String = "", val headers: List<HeaderEntry> = emptyList(), /** Text of the sent body when the protocol has one (SQL: the prepared statements with their bound values). */ val body: String? = null)

/** Response handed to post-response/test scripts. Supply [body] (text) or [bodyBase64] (binary). */
@Serializable
data class ResponseView(
    val code: Int,
    val status: String = "",
    val headers: List<HeaderEntry> = emptyList(),
    val body: String? = null,
    val bodyBase64: String? = null,
    val responseTime: Long = 0,
    val size: Long? = null,
    /** Frames of a streaming protocol (both directions, in order); empty for request/response protocols. */
    val frames: List<FrameView> = emptyList(),
)

/**
 * One frame of a streamed exchange as `response.frames[i]` shows it. [direction] `in` (received) or `out` (sent), [timeMs] since the
 * start of the exchange, [type] the frame kind (`text`, `binary`, `event`, `publish`...), [event]/[id] when the protocol has them (SSE,
 * Socket.IO), [meta] every protocol-specific field (`topic`, `qos`...). [data] is the text; binary frames carry [dataBase64] instead.
 */
@Serializable
data class FrameView(
    val index: Int, val direction: String, val timeMs: Long, val type: String, val size: Int,
    val event: String? = null, val id: String? = null, val meta: Map<String, String> = emptyMap(),
    val data: String? = null, val dataBase64: String? = null,
)

/** Variable scopes visible to scripts. Values are JSON so that numbers/booleans/objects round-trip. */
@Serializable
data class ScopedVariables(
    val global: Map<String, JsonElement> = emptyMap(),
    val collection: Map<String, JsonElement> = emptyMap(),
    val environment: Map<String, JsonElement> = emptyMap(),
    val local: Map<String, JsonElement> = emptyMap(),
    val iterationData: Map<String, JsonElement> = emptyMap(),
)

@Serializable
data class ScriptInfo(
    val eventName: String? = null,
    val requestName: String = "",
    val requestId: String = "",
    val iteration: Int = 0,
    val iterationCount: Int = 1,
)

/** Everything a script can see (see FR-JS-02). */
data class ScriptContext(
    val phase: ScriptPhase,
    val request: RequestView? = null,
    val response: ResponseView? = null,
    val variables: ScopedVariables = ScopedVariables(),
    val info: ScriptInfo = ScriptInfo(),
    val cookies: Map<String, String> = emptyMap(),
    val environmentName: String = "",
    /** Directory (collection-root relative, `/`-separated, leading slash) that relative `require()` resolves against. */
    val scriptDir: String = "/",
    /**
     * The seven-layer variable snapshot behind the `variables` API (FR-JS-14). When null it is derived from [variables]
     * (`local` becomes the runtime layer, `iterationData` the iteration layer).
     */
    val layers: VariableLayers? = null,
    /** Set when the script is run to answer a tool call of an `ai` conversation: `lh.ai.onToolCall` handlers then run after the script body. */
    val aiToolCall: AiToolCallInfo? = null,
)

/** A tool call the model made, as the `lh.ai.onToolCall` handler receives it. [arguments] is null when the model's text is not valid JSON. */
@Serializable
data class AiToolCallInfo(val id: String, val name: String, val arguments: JsonElement? = null, val argumentsRaw: String = "")

/**
 * What the `variables` API sees, one map per scope, lowest precedence first (matches `lh.vars.Scope`):
 * global < collection < environment < folder < request < runtime < iteration. Values are JSON (strings from the runner;
 * numbers/booleans/objects when a script stored them).
 *
 * @property secrets layer name -> names flagged secret
 * @property origins layer name -> where the layer comes from (environment name, folder path, `collection`, request path)
 * @property nameOrigins layer name -> variable name -> origin, for layers whose variables come from several places (folder)
 * @property dynamic dynamic variables (`$guid`...) already pinned for this request execution (name -> value)
 * @property externals names referenced by variables that an external source (`kp:`, `.env`, `process.env`) handles; they stay
 *   `{{placeholders}}` in synchronous reads and are resolved by `variables.resolve()` / `variables.expandAsync()`
 */
@Serializable
data class VariableLayers(
    val global: Map<String, JsonElement> = emptyMap(),
    val collection: Map<String, JsonElement> = emptyMap(),
    val environment: Map<String, JsonElement> = emptyMap(),
    val folder: Map<String, JsonElement> = emptyMap(),
    val request: Map<String, JsonElement> = emptyMap(),
    val runtime: Map<String, JsonElement> = emptyMap(),
    val iteration: Map<String, JsonElement> = emptyMap(),
    val secrets: Map<String, List<String>> = emptyMap(),
    val origins: Map<String, String> = emptyMap(),
    val nameOrigins: Map<String, Map<String, String>> = emptyMap(),
    val dynamic: Map<String, String> = emptyMap(),
    val externals: List<String> = emptyList(),
) {
    companion object {
        /** Layer names as used in JSON and in the `{scope}` option of the JS API. */
        val NAMES = listOf("global", "collection", "environment", "folder", "request", "runtime", "iteration")

        fun from(v: ScopedVariables) = VariableLayers(
            global = v.global, collection = v.collection, environment = v.environment, runtime = v.local, iteration = v.iterationData,
        )
    }
}

@Serializable data class TestOutcome(val name: String, val passed: Boolean, val skipped: Boolean = false, val error: String? = null)

/** [LOCAL] is the runtime scope (`pm.variables`, `bru.setVar`, `variables.set` without a scope). */
enum class VariableScope { GLOBAL, COLLECTION, ENVIRONMENT, FOLDER, REQUEST, LOCAL, ITERATION_DATA }
/** [key] is the absolute (dotted) accessor; objects were flattened to their leaves. [secret] is set for `{secret: true}` writes. */
data class VariableChange(val scope: VariableScope, val key: String, val value: JsonElement?, val deleted: Boolean, val secret: Boolean = false)

@Serializable data class CookieChange(val op: String, val name: String? = null, val value: String? = null)
data class NextRequest(val name: String?)
data class ScriptError(val name: String, val message: String, val stack: String?, val timedOut: Boolean = false)

/**
 * Result of one script run. [ok] is false when the script threw or was not allowed to run; tests recorded
 * before the failure are still returned. [skippedUntrusted] is set when the trust gate refused to run it.
 */
data class ScriptOutcome(
    val ok: Boolean,
    val skippedUntrusted: Boolean = false,
    val tests: List<TestOutcome> = emptyList(),
    val variables: ScopedVariables = ScopedVariables(),
    /** The final seven layers (typed, objects not flattened): feed them into the next script of the same phase. */
    val layers: VariableLayers? = null,
    val changes: List<VariableChange> = emptyList(),
    val request: RequestView? = null,
    val nextRequest: NextRequest? = null,
    val skipRequest: Boolean = false,
    val cookieChanges: List<CookieChange> = emptyList(),
    val console: List<String> = emptyList(),
    val error: ScriptError? = null,
    /** Errors thrown inside timer callbacks / fire-and-forget promises that the script did not handle. */
    val unhandledErrors: List<String> = emptyList(),
    /** Result of the `lh.ai.onToolCall` handler ([aiToolFailed]: it threw, the text is the error message); null when no handler answered. */
    val aiToolResult: String? = null,
    val aiToolFailed: Boolean = false,
) {
    val failedTests: List<TestOutcome> get() = tests.filter { !it.passed && !it.skipped }
    val allPassed: Boolean get() = ok && failedTests.isEmpty()
}

/** Network access for `fetch`, `lh.sendRequest`, `pm.sendRequest`. Wire this to the HTTP engine (runner does). */
fun interface HttpBridge { suspend fun send(request: BridgeRequest): BridgeResponse }

class BridgeRequest(
    val url: String, val method: String, val headers: List<Pair<String, String>>, val body: ByteArray?,
    val timeoutMs: Long? = null, val followRedirects: Boolean = true,
)

class BridgeResponse(
    val status: Int, val statusText: String, val headers: List<Pair<String, String>>, val body: ByteArray,
    val responseTimeMs: Long = 0, val url: String = "",
)

/**
 * Resolves references that live outside the variable scopes (`kp:` secrets, `.env`, `process.env`) for
 * `variables.resolve()` / `variables.expandAsync()`. Must be side-effect free for names it does not handle.
 */
fun interface ExternalResolver { suspend fun resolve(name: String): String? }

/** Backs `bru.runRequest(path)`. */
fun interface RequestRunner { suspend fun run(path: String): BridgeResponse }

data class SessionOptions(
    /** Compat shims to load. `lh.*` is always available. */
    val compat: Set<Compat> = emptySet(),
    val limits: ScriptLimits = ScriptLimits(),
    val http: HttpBridge? = null,
    val requestRunner: RequestRunner? = null,
    /** Root folder for collection-relative `require('./x.js')`. Null disables relative requires. */
    val collectionRoot: java.nio.file.Path? = null,
    /** Directory of global script libraries (`require('x')` falls back to it; `global:x` uses it). Null: no global libraries (headless default). */
    val globalLibraries: java.nio.file.Path? = null,
    /** Exposed read-only to scripts as `bru.getProcessEnv` / `lh.env.processEnv`. Empty by default (nothing leaks). */
    val processEnv: Map<String, String> = emptyMap(),
    val collectionPath: String = "",
    /** Backs the asynchronous half of the `variables` API (`kp:` references etc.). Null: such references stay placeholders. */
    val externals: ExternalResolver? = null,
)
