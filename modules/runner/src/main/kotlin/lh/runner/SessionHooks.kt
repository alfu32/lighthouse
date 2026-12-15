package lh.runner

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.model.Body
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.script.ScriptEngine
import lh.script.ScriptLimits
import lh.script.api.BodyView
import lh.script.api.BridgeRequest
import lh.script.api.BridgeResponse
import lh.script.api.Compat
import lh.script.api.HeaderEntry
import lh.script.api.HttpBridge
import lh.script.api.RequestRunner
import lh.script.api.RequestView
import lh.script.api.ResponseView
import lh.script.api.ScopedVariables
import lh.script.api.ScriptContext
import lh.script.api.ScriptInfo
import lh.script.api.ScriptSession
import lh.script.api.SessionOptions
import lh.script.api.VariableScope
import lh.vars.Scope

/** Which compatibility shims (`pm.*`, `bru.*`) to load: [Auto] scans the scripts for `pm`/`postman` and `bru`. */
sealed interface CompatMode {
    data object Auto : CompatMode
    data class Fixed(val compat: Set<Compat>) : CompatMode

    companion object {
        val NONE = Fixed(emptySet())
        val ALL = Fixed(setOf(Compat.PM, Compat.BRU))

        /** Parses `auto`, `none`, `all` or a comma list of `pm`/`bru`. */
        fun parse(text: String): CompatMode = when (val t = text.trim().lowercase()) {
            "auto", "" -> Auto
            "none" -> NONE
            "all" -> ALL
            else -> Fixed(t.split(',').map { it.trim() }.filter { it.isNotEmpty() }.map {
                when (it) { "pm", "postman" -> Compat.PM; "bru", "bruno" -> Compat.BRU; else -> throw IllegalArgumentException("unknown compat '$it' (auto, none, all, pm, bru)") }
            }.toSet())
        }
    }
}

/**
 * Default [ScriptHooks]: runs scripts through Stream H's [ScriptSession] (native `lh.*`, plus the `pm.*`/`bru.*` shims
 * and bundled `require()` modules). Network access from scripts goes through [http] (the run's own protocol engine, so
 * `fetch`/`sendRequest` share cookies, proxy and TLS settings with the requests themselves).
 *
 * Variable scope mapping (the session has five scopes, the runner seven): `local` carries folder < request < runtime
 * variables (writes land in runtime); `iterationData`, `environment`, `collection`, `global` map one to one.
 * Script-set values are stringified (objects/arrays as JSON) because runner scopes are string maps.
 * Cookie changes made by scripts (`pm.cookies.jar()`) are not persisted.
 */
class ScriptSessionHooks(
    private val engine: ScriptEngine,
    private val http: HttpBridge? = null,
    private val compat: CompatMode = CompatMode.Auto,
    private val defaultTimeoutMs: Long = 30_000,
    private val processEnv: Map<String, String> = emptyMap(),
) : ScriptHooks {

    override suspend fun run(call: ScriptCall): ScriptOutcome {
        if (call.scripts.isEmpty()) return ScriptOutcome.EMPTY
        val shims = when (compat) {
            is CompatMode.Fixed -> compat.compat
            CompatMode.Auto -> buildSet {
                val text = call.scripts.joinToString("\n") { it.code }
                if (PM_USE.containsMatchIn(text)) add(Compat.PM)
                if (BRU_USE.containsMatchIn(text)) add(Compat.BRU)
            }
        }
        val runner = call.runRequest?.let { rr -> RequestRunner { path -> rr(path).toBridge() } }
        val session = ScriptSession(
            engine,
            SessionOptions(
                compat = shims, limits = ScriptLimits(timeoutMs = call.timeoutMs ?: defaultTimeoutMs), http = http, requestRunner = runner,
                collectionRoot = call.collectionRoot, processEnv = processEnv,
            ),
        )

        val before = call.request
        var request = RequestView(
            name = call.requestName, method = before.method, url = before.url,
            headers = before.headers.map { HeaderEntry(it.first, it.second) },
            body = before.body?.let { BodyView(mode = "raw", raw = it) } ?: BodyView(),
        )
        var variables = scopedVariables(call.scopes)
        val response = call.response?.let { r ->
            ResponseView(code = r.status, status = r.statusText, headers = r.headers.map { HeaderEntry(it.first, it.second) }, body = r.body, responseTime = r.timeMs)
        }
        val phase = when (call.phase) { ScriptPhase.PRE_REQUEST -> lh.script.api.ScriptPhase.PRE; ScriptPhase.POST_RESPONSE -> lh.script.api.ScriptPhase.POST; ScriptPhase.TESTS -> lh.script.api.ScriptPhase.TESTS }
        val scriptDir = "/" + call.requestPath.substringBeforeLast('/', "").trim('/')

        val tests = ArrayList<ScriptTest>()
        val updates = ArrayList<VarUpdate>()
        val console = ArrayList<String>()
        var nextSet = false
        var next: String? = null
        var skip = false
        var error: String? = null

        for (src in call.scripts) {
            val context = ScriptContext(
                phase = phase, request = request, response = response, variables = variables,
                info = ScriptInfo(requestName = call.requestName, requestId = call.requestPath, iteration = call.iteration - 1, iterationCount = call.iterationCount),
                environmentName = call.environmentName, scriptDir = scriptDir,
            )
            val o = session.run(src.code, context, trusted = true, sourceName = src.origin)
            console += o.console
            o.unhandledErrors.forEach { console += "unhandled error in script: $it" }
            for (t in o.tests) {
                if (t.skipped) console += "test skipped: ${t.name}" else tests += ScriptTest(t.name, t.passed, t.error)
            }
            o.changes.forEach { c -> mapScope(c.scope)?.let { updates += VarUpdate(it, c.key, if (c.deleted) null else c.value?.asText()) } }
            variables = o.variables
            o.request?.let { request = it }
            o.nextRequest?.let { nextSet = true; next = it.name }
            o.error?.let { e -> error = describe(e.name, e.message, e.stack, src.origin); break }
            if (o.skipRequest) { skip = true; break }
        }

        val headerChanges = LinkedHashMap<String, String?>()
        val oldHeaders = before.headers
        request.headers.filterNot { it.disabled }.forEach { h ->
            if (oldHeaders.none { it.first.equals(h.key, true) && it.second == h.value }) headerChanges[h.key] = h.value
        }
        oldHeaders.forEach { (k, _) -> if (request.headers.none { it.key.equals(k, true) && !it.disabled }) headerChanges[k] = null }
        val newBody = request.body.takeIf { it.mode == "raw" }?.raw?.takeIf { it != before.body }
        return ScriptOutcome(
            tests = tests, updates = updates, console = console, nextRequestSet = nextSet, nextRequest = next, skip = skip,
            headers = headerChanges, method = request.method.takeIf { !it.equals(before.method, true) }?.uppercase(),
            url = request.url.takeIf { it != before.url }, body = newBody, error = error,
        )
    }

    private fun describe(name: String, message: String, stack: String?, origin: String): String {
        val head = if (message.startsWith(name)) message else "$name: $message"
        val where = stack?.lineSequence()?.firstOrNull { it.contains(".js:") || it.contains(origin) }?.trim()
        return if (where != null) "$head ($where)" else "$head [$origin]"
    }

    private fun scopedVariables(s: Map<Scope, Map<String, String>>): ScopedVariables {
        fun m(scope: Scope) = s[scope].orEmpty().mapValues { (_, v) -> JsonPrimitive(v) as JsonElement }
        return ScopedVariables(
            global = m(Scope.GLOBAL), collection = m(Scope.COLLECTION), environment = m(Scope.ENVIRONMENT),
            local = m(Scope.FOLDER) + m(Scope.REQUEST) + m(Scope.RUNTIME), iterationData = m(Scope.ITERATION_DATA),
        )
    }

    private fun mapScope(s: VariableScope): Scope? = when (s) {
        VariableScope.GLOBAL -> Scope.GLOBAL; VariableScope.COLLECTION -> Scope.COLLECTION; VariableScope.ENVIRONMENT -> Scope.ENVIRONMENT
        VariableScope.LOCAL -> Scope.RUNTIME; VariableScope.ITERATION_DATA -> null // read-only data row
    }

    private fun JsonElement.asText(): String = when (this) { is JsonNull -> ""; is JsonPrimitive -> content; else -> toString() }

    private fun ScriptResponseView.toBridge() = BridgeResponse(status, statusText, headers, body.toByteArray(Charsets.UTF_8), timeMs)

    private companion object {
        val PM_USE = Regex("""\b(pm|postman)\s*[.\[]""")
        val BRU_USE = Regex("""\b(bru|req|res)\s*[.\[]|^\s*test\s*\(""", RegexOption.MULTILINE)
    }
}

/**
 * [HttpBridge] backed by a protocol engine: `fetch`, `lh.sendRequest`, `pm.sendRequest`, `bru.sendRequest` use the run's
 * HTTP engine, so cookies, proxy and TLS options are shared with the collection's own requests.
 */
class EngineHttpBridge(private val engine: ProtocolEngine) : HttpBridge {
    override suspend fun send(request: BridgeRequest): BridgeResponse {
        val ct = request.headers.firstOrNull { it.first.equals("Content-Type", true) }?.second
        val rest = request.headers.filterNot { it.first.equals("Content-Type", true) }.map { KeyValue(it.first, it.second) }
        val raw = request.body
        val body: Body = if (raw == null || raw.isEmpty()) Body.None else Body.Text(ct ?: "text/plain", String(raw, Charsets.UTF_8))
        val headers = if (body == Body.None && ct != null) rest + KeyValue("Content-Type", ct) else rest
        val spec = HttpSpec(
            method = request.method, url = request.url, headers = headers, body = body,
            options = HttpOptions(followRedirects = request.followRedirects, timeoutMs = request.timeoutMs),
        )
        val started = System.nanoTime()
        var response: lh.exec.HttpResponse? = null
        var failure: String? = null
        engine.execute(ResolvedRequest(Request(name = "script request", http = spec), emptyMap())).collect { e ->
            when (e) { is ExecEvent.Response -> response = e.response; is ExecEvent.Failed -> failure = e.error; else -> {} }
        }
        val r = response ?: throw IllegalStateException(failure ?: "no response from ${request.url}")
        return BridgeResponse(r.status, r.statusText, r.headers, r.body, (System.nanoTime() - started) / 1_000_000, request.url)
    }
}
