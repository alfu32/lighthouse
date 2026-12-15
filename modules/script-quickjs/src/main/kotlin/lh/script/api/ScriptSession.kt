package lh.script.api

import java.security.SecureRandom
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import lh.script.ScriptEngine
import lh.script.ScriptInput

/**
 * Facade the runner and mock engine use to execute user scripts (FR-JS-01..08, 02 §5).
 *
 * One session = one configuration (compat shims, limits, network bridge); it can run many scripts, concurrently.
 * Each [run] is isolated: a fresh JS context, its own host-call token, and nothing shared except what the caller passes.
 *
 * **Trust gate (T1.4.9):** scripts only run when `trusted == true`. Imported/untrusted collections get a
 * [ScriptOutcome] with `skippedUntrusted = true` and the variables untouched; nothing is evaluated.
 */
class ScriptSession(private val engine: ScriptEngine, private val options: SessionOptions = SessionOptions()) {
    private val dispatcher = HostDispatcher.forEngine(engine)
    private val random = SecureRandom()

    suspend fun run(script: String, context: ScriptContext, trusted: Boolean = false, sourceName: String = "script.js"): ScriptOutcome {
        if (!trusted) {
            return ScriptOutcome(
                ok = false, skippedUntrusted = true, variables = context.variables, request = context.request,
                error = ScriptError("UntrustedCollection", "Scripts are disabled until this collection is trusted (CLI: --trust or LH_TRUST=1).", null),
            )
        }
        if (script.isBlank()) return ScriptOutcome(ok = true, variables = context.variables, request = context.request)

        val state = RunState(options)
        val token = dispatcher.open(state)
        try {
            val ctx = contextJson(token, context)
            val bundle = try {
                ScriptBundle.build(script, ctx.toString(), options, context)
            } catch (e: ModuleResolutionException) {
                return failed(context, state, ScriptError("ModuleResolutionError", e.message ?: "module resolution failed", null))
            }
            val result = engine.run(ScriptInput(bundle.source, sourceName, buildJsonObject { put("__lh", ctx) }.toString(), options.limits))
            if (!result.ok || result.resultJson == null) {
                val msg = result.errorMessage ?: "script failed"
                val timedOut = msg.contains("timed out", ignoreCase = true)
                return failed(context, state, ScriptError(msg.substringBefore(':', "Error").takeIf { !it.contains(' ') } ?: "Error", msg, mapStack(result.stack, sourceName, bundle.userStartLine), timedOut), result.console)
            }
            return interpret(Json.parseToJsonElement(result.resultJson!!).jsonObject, context, result.console, sourceName, bundle.userStartLine)
        } finally {
            dispatcher.close(token)
        }
    }

    // ------------------------------------------------------------------------------------------------ in

    private fun contextJson(token: String, c: ScriptContext): JsonObject = buildJsonObject {
        put("token", token); put("phase", c.phase.js); put("environmentName", c.environmentName); put("scriptDir", c.scriptDir)
        put("collectionPath", options.collectionPath)
        put("info", JSON.encodeToJsonElement(ScriptInfo.serializer(), c.info.copy(eventName = c.info.eventName ?: if (c.phase == ScriptPhase.PRE) "prerequest" else "test")))
        put("vars", JSON.encodeToJsonElement(VariableLayers.serializer(), c.layers ?: VariableLayers.from(c.variables)))
        c.request?.let { put("request", JSON.encodeToJsonElement(RequestView.serializer(), it)) }
        c.response?.let { put("response", JSON.encodeToJsonElement(ResponseView.serializer(), it)) }
        c.aiToolCall?.let { put("aiToolCall", JSON.encodeToJsonElement(AiToolCallInfo.serializer(), it)) }
        put("cookies", JsonObject(c.cookies.mapValues { JsonPrimitive(it.value) }))
        put("processEnv", JsonObject(options.processEnv.mapValues { JsonPrimitive(it.value) }))
        put("entropy", JsonArray(ByteArray(1024).also(random::nextBytes).map { JsonPrimitive(it.toInt() and 0xff) }))
    }

    // ------------------------------------------------------------------------------------------------ out

    private fun failed(c: ScriptContext, state: RunState, error: ScriptError, console: List<String> = emptyList()) = ScriptOutcome(
        ok = false, tests = state.liveTests.toList(), variables = c.variables, layers = c.layers, request = c.request, error = error, console = console,
    )

    private fun interpret(o: JsonObject, c: ScriptContext, console: List<String>, name: String, userStart: Int): ScriptOutcome {
        val err = (o["error"] as? JsonObject)?.let {
            ScriptError(it["name"]?.jsonPrimitive?.contentOrNull ?: "Error", it["message"]?.jsonPrimitive?.contentOrNull ?: "", mapStack(it["stack"]?.takeIf { s -> s !is JsonNull }?.jsonPrimitive?.contentOrNull, name, userStart))
        }
        val tests = (o["tests"] as? JsonArray).orEmpty().map { JSON.decodeFromJsonElement(TestOutcome.serializer(), it) }
        val vars = (o["variables"] as? JsonObject)?.let { v ->
            fun scope(n: String): Map<String, JsonElement> = (v[n] as? JsonObject)?.toMap().orEmpty()
            ScopedVariables(scope("global"), scope("collection"), scope("environment"), scope("local"), scope("iterationData"))
        } ?: c.variables
        val layers = (o["layers"] as? JsonObject)?.let { JSON.decodeFromJsonElement(VariableLayers.serializer(), it) } ?: c.layers
        val changes = (o["varChanges"] as? JsonArray).orEmpty().mapNotNull { e ->
            val ch = e as? JsonObject ?: return@mapNotNull null
            val scope = when (ch["scope"]?.jsonPrimitive?.contentOrNull) {
                "global" -> VariableScope.GLOBAL; "collection" -> VariableScope.COLLECTION; "environment" -> VariableScope.ENVIRONMENT
                "folder" -> VariableScope.FOLDER; "request" -> VariableScope.REQUEST; "runtime" -> VariableScope.LOCAL
                "iteration" -> VariableScope.ITERATION_DATA; else -> return@mapNotNull null
            }
            val deleted = ch["deleted"]?.jsonPrimitive?.booleanOrNull ?: false
            VariableChange(scope, ch["key"]!!.jsonPrimitive.content, if (deleted) null else ch["value"], deleted, ch["secret"]?.jsonPrimitive?.booleanOrNull ?: false)
        }
        val request = (o["request"] as? JsonObject)?.let { JSON.decodeFromJsonElement(RequestView.serializer(), it) }
        val next = (o["nextRequest"] as? JsonObject)?.let { NextRequest(it["value"]?.takeIf { v -> v !is JsonNull }?.jsonPrimitive?.contentOrNull) }
        val cookieChanges = (o["cookieChanges"] as? JsonArray).orEmpty().map { JSON.decodeFromJsonElement(CookieChange.serializer(), it) }
        return ScriptOutcome(
            ok = err == null, tests = tests, variables = vars, layers = layers, changes = changes, request = request ?: c.request, nextRequest = next,
            skipRequest = o["skipRequest"]?.jsonPrimitive?.booleanOrNull ?: false, cookieChanges = cookieChanges, console = console, error = err,
            unhandledErrors = (o["errors"] as? JsonArray).orEmpty().map { it.jsonPrimitive.content },
            aiToolResult = (o["aiToolResult"] as? JsonObject)?.get("text")?.jsonPrimitive?.contentOrNull,
            aiToolFailed = (o["aiToolResult"] as? JsonObject)?.get("failed")?.jsonPrimitive?.booleanOrNull ?: false,
        )
    }

    /** Rewrites `script.js:LINE` so that line 1 is the first line of the user's script (the bootstrap precedes it). */
    private fun mapStack(stack: String?, name: String, userStart: Int): String? {
        if (stack == null) return null
        return Regex("""${Regex.escape(name)}:(\d+)(?::(\d+))?""").replace(stack) { m ->
            val line = m.groupValues[1].toInt()
            if (line >= userStart) "$name:${line - userStart + 1}${m.groupValues[2].let { if (it.isEmpty()) "" else ":$it" }}"
            else "<lh-bootstrap>:$line"
        }
    }

    private companion object {
        val JSON = Json { encodeDefaults = true; ignoreUnknownKeys = true }
    }
}
