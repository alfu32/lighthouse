package lh.script.api

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import lh.script.quickjs.QuickJsScriptEngine
import org.junit.jupiter.api.Assumptions.assumeTrue

/** Shared fixtures: a real QuickJS engine plus a scriptable fake network. */
object Fixtures {
    val engine: QuickJsScriptEngine by lazy { QuickJsScriptEngine(2) }
    fun requireNatives() = assumeTrue(QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform (set -Plh.quickjs.jar)")

    fun s(v: String): JsonElement = JsonPrimitive(v)

    /** A fake HttpBridge that records requests and replies from [handler]. */
    class FakeHttp(val handler: (BridgeRequest) -> BridgeResponse = { BridgeResponse(200, "OK", listOf("content-type" to "application/json"), """{"ok":true}""".toByteArray(), 7, it.url) }) : HttpBridge {
        val seen = java.util.Collections.synchronizedList(ArrayList<BridgeRequest>())
        override suspend fun send(request: BridgeRequest): BridgeResponse { seen += request; return handler(request) }
    }

    fun session(compat: Set<Compat> = emptySet(), http: HttpBridge? = null, root: java.nio.file.Path? = null, env: Map<String, String> = emptyMap(), limits: lh.script.ScriptLimits = lh.script.ScriptLimits()) =
        ScriptSession(engine, SessionOptions(compat = compat, http = http, collectionRoot = root, processEnv = env, limits = limits))

    val jsonResponse = ResponseView(
        code = 200, status = "OK", headers = listOf(HeaderEntry("Content-Type", "application/json"), HeaderEntry("X-Request-Id", "abc-123")),
        body = """{"id":42,"name":"Widget","tags":["a","b"],"price":9.5,"nested":{"ok":true}}""", responseTime = 120, size = 70,
    )

    fun post(response: ResponseView = jsonResponse, vars: ScopedVariables = ScopedVariables(), req: RequestView = RequestView(name = "Get widget", method = "GET", url = "https://api.example.com/widgets/42")) =
        ScriptContext(ScriptPhase.POST, request = req, response = response, variables = vars)
    fun pre(vars: ScopedVariables = ScopedVariables(), req: RequestView = RequestView(name = "Create", method = "POST", url = "https://api.example.com/widgets", headers = listOf(HeaderEntry("Accept", "application/json")))) =
        ScriptContext(ScriptPhase.PRE, request = req, variables = vars)

    fun run(script: String, ctx: ScriptContext = post(), compat: Set<Compat> = emptySet(), http: HttpBridge? = null, root: java.nio.file.Path? = null, trusted: Boolean = true): ScriptOutcome =
        runBlocking { session(compat, http, root).run(script, ctx, trusted) }
}
