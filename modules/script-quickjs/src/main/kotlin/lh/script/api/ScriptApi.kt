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
)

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
)

@Serializable data class TestOutcome(val name: String, val passed: Boolean, val skipped: Boolean = false, val error: String? = null)

enum class VariableScope { GLOBAL, COLLECTION, ENVIRONMENT, LOCAL, ITERATION_DATA }
data class VariableChange(val scope: VariableScope, val key: String, val value: JsonElement?, val deleted: Boolean)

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
    val changes: List<VariableChange> = emptyList(),
    val request: RequestView? = null,
    val nextRequest: NextRequest? = null,
    val skipRequest: Boolean = false,
    val cookieChanges: List<CookieChange> = emptyList(),
    val console: List<String> = emptyList(),
    val error: ScriptError? = null,
    /** Errors thrown inside timer callbacks / fire-and-forget promises that the script did not handle. */
    val unhandledErrors: List<String> = emptyList(),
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
    /** Exposed read-only to scripts as `bru.getProcessEnv` / `lh.env.processEnv`. Empty by default (nothing leaks). */
    val processEnv: Map<String, String> = emptyMap(),
    val collectionPath: String = "",
)
