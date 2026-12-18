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
import lh.script.api.SentView
import lh.script.api.RequestRunner
import lh.script.api.RequestView
import lh.script.api.ResponseView
import lh.script.api.ScriptContext
import lh.script.api.ScriptInfo
import lh.script.api.ScriptSession
import lh.script.api.ExternalResolver
import lh.script.api.VariableLayers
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
 * Variable scopes: the runner's seven scopes (global, collection, environment, folder, request, runtime, iteration data) reach the
 * scripts one to one through the `variables` API (FR-JS-14); the legacy `local` scope of `pm.variables` / `bru.getVar` reads runtime,
 * then request, then folder and writes to runtime. Script-set values are stringified (arrays as JSON, objects flattened to dotted
 * names) because runner scopes are string maps.
 * Cookie changes made by scripts (`pm.cookies.jar()`) are not persisted.
 */
class ScriptSessionHooks(
    private val engine: ScriptEngine,
    private val http: HttpBridge? = null,
    private val compat: CompatMode = CompatMode.Auto,
    private val defaultTimeoutMs: Long = 30_000,
    private val processEnv: Map<String, String> = emptyMap(),
    /** Global script libraries (`lh run --scripts DIR`); null: none. The desktop's own folder is never read implicitly. */
    private val globalLibraries: java.nio.file.Path? = null,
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
                compat = shims, limits = ScriptLimits(timeoutMs = call.timeoutMs ?: defaultTimeoutMs), http = (http as? PolicyHttpBridge)?.withPolicy(call.tls) ?: http, requestRunner = runner,
                collectionRoot = call.collectionRoot, globalLibraries = globalLibraries, processEnv = processEnv,
                externals = call.vars.lookupExternal?.let { lookup -> ExternalResolver { name -> lookup(name) } },
            ),
        )

        val before = call.request
        var request = RequestView(
            name = call.requestName, method = before.method, url = before.url,
            headers = before.headers.map { HeaderEntry(it.first, it.second) },
            body = before.body?.let { BodyView(mode = "raw", raw = it) } ?: BodyView(),
            sent = before.sent?.let { SentView(it.method, it.url, it.httpVersion, it.headers.map { h -> HeaderEntry(h.first, h.second) }, it.body) },
        )
        var layers = layersOf(call)
        val response = call.response?.let { r ->
            ResponseView(code = r.status, status = r.statusText, headers = r.headers.map { HeaderEntry(it.first, it.second) }, body = r.body, responseTime = r.timeMs, frames = r.frames)
        }
        val phase = when (call.phase) { ScriptPhase.PRE_REQUEST -> lh.script.api.ScriptPhase.PRE; ScriptPhase.POST_RESPONSE -> lh.script.api.ScriptPhase.POST; ScriptPhase.TESTS -> lh.script.api.ScriptPhase.TESTS }
        val requestDir = "/" + call.requestPath.substringBeforeLast('/', "").trim('/')
        /** Relative `require()` and the library search start at the directory of the item that defines the script (collection, folder, request). */
        fun dirOf(origin: String): String = when (origin) {
            "collection" -> "/"
            "request" -> requestDir
            else -> if (call.collectionRoot?.resolve(origin)?.let { java.nio.file.Files.isDirectory(it) } == true) "/" + origin.trim('/') else requestDir
        }

        val tests = ArrayList<ScriptTest>()
        val updates = ArrayList<VarUpdate>()
        val console = ArrayList<String>()
        var nextSet = false
        var next: String? = null
        var skip = false
        var error: String? = null
        var toolResult: String? = null
        var toolFailed = false

        for (src in call.scripts) {
            val context = ScriptContext(
                phase = phase, request = request, response = response, layers = layers,
                info = ScriptInfo(requestName = call.requestName, requestId = call.requestPath, iteration = call.iteration - 1, iterationCount = call.iterationCount),
                environmentName = call.environmentName, scriptDir = dirOf(src.origin),
                aiToolCall = call.aiToolCall?.let { t -> lh.script.api.AiToolCallInfo(t.id, t.name, runCatching { kotlinx.serialization.json.Json.parseToJsonElement(t.argumentsJson) }.getOrNull(), t.argumentsJson) },
            )
            val o = session.run(src.code, context, trusted = true, sourceName = src.origin)
            val phaseLabel = when (call.phase) { ScriptPhase.PRE_REQUEST -> "pre-request"; ScriptPhase.POST_RESPONSE -> "post-response"; ScriptPhase.TESTS -> "tests" }
            o.console.forEach { console += lh.script.ConsoleLine.format(phaseLabel, src.origin, it) }
            o.unhandledErrors.forEach { console += lh.script.ConsoleLine.format(phaseLabel, src.origin, "[error] unhandled error in script: $it") }
            for (t in o.tests) {
                if (t.skipped) console += "test skipped: ${t.name}" else tests += ScriptTest(t.name, t.passed, t.error)
            }
            o.changes.forEach { c -> mapScope(c.scope)?.let { updates += VarUpdate(it, c.key, if (c.deleted) null else c.value?.asText(), c.secret) } }
            o.layers?.let { layers = it }
            o.request?.let { request = it }
            if (toolResult == null && o.aiToolResult != null) { toolResult = o.aiToolResult; toolFailed = o.aiToolFailed }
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
            url = request.url.takeIf { it != before.url }, body = newBody, error = error, toolResult = toolResult, toolFailed = toolFailed,
        )
    }

    private fun describe(name: String, message: String, stack: String?, origin: String): String {
        val head = if (message.startsWith(name)) message else "$name: $message"
        val where = stack?.lineSequence()?.firstOrNull { it.contains(".js:") || it.contains(origin) }?.trim()
        return if (where != null) "$head ($where)" else "$head [$origin]"
    }

    /** The seven-layer snapshot behind the scripts' `variables` API (FR-JS-14), from the runner's scope maps. */
    private fun layersOf(call: ScriptCall): VariableLayers {
        fun m(scope: Scope) = call.scopes[scope].orEmpty().mapValues { (_, v) -> JsonPrimitive(v) as JsonElement }
        val v = call.vars
        val named = listOf("global" to Scope.GLOBAL, "collection" to Scope.COLLECTION, "environment" to Scope.ENVIRONMENT, "folder" to Scope.FOLDER,
            "request" to Scope.REQUEST, "runtime" to Scope.RUNTIME, "iteration" to Scope.ITERATION_DATA)
        val secrets = named.mapNotNull { (n, sc) -> call.scopes[sc].orEmpty().keys.filter { it in v.secretNames }.takeIf { it.isNotEmpty() }?.let { n to it } }.toMap()
        // References made by variable values: dynamic ones are pinned for this request execution, external ones (kp:, .env...) are
        // listed (never resolved here) so the script can tell a deferred secret from a missing variable.
        val defined = call.scopes.values.flatMapTo(HashSet()) { it.keys }
        val refs = LinkedHashSet<String>()
        call.scopes.values.forEach { values -> values.values.forEach { raw -> if (raw.contains("{{")) REF.findAll(raw).forEach { refs += it.groupValues[1] } } }
        val dynamic = LinkedHashMap<String, String>()
        val externals = ArrayList<String>()
        for (r in refs) {
            if (r in defined) continue
            if (r.startsWith("$")) v.dynamic?.invoke(r)?.let { dynamic[r] = it } else if (v.handlesExternal(r)) externals += r
        }
        return VariableLayers(
            global = m(Scope.GLOBAL), collection = m(Scope.COLLECTION), environment = m(Scope.ENVIRONMENT), folder = m(Scope.FOLDER),
            request = m(Scope.REQUEST), runtime = m(Scope.RUNTIME), iteration = m(Scope.ITERATION_DATA),
            secrets = secrets,
            origins = named.mapNotNull { (n, sc) -> v.origins[sc]?.let { n to it } }.toMap(),
            nameOrigins = named.mapNotNull { (n, sc) -> v.nameOrigins[sc]?.takeIf { it.isNotEmpty() }?.let { n to it } }.toMap(),
            dynamic = dynamic, externals = externals,
        )
    }

    private fun mapScope(s: VariableScope): Scope? = when (s) {
        VariableScope.GLOBAL -> Scope.GLOBAL; VariableScope.COLLECTION -> Scope.COLLECTION; VariableScope.ENVIRONMENT -> Scope.ENVIRONMENT
        VariableScope.FOLDER -> Scope.FOLDER; VariableScope.REQUEST -> Scope.REQUEST
        VariableScope.LOCAL -> Scope.RUNTIME; VariableScope.ITERATION_DATA -> null // read-only data row
    }

    private fun JsonElement.asText(): String = when (this) { is JsonNull -> ""; is JsonPrimitive -> content; else -> toString() }

    private fun ScriptResponseView.toBridge() = BridgeResponse(status, statusText, headers, body.toByteArray(Charsets.UTF_8), timeMs)

    private companion object {
        val REF = Regex("""\{\{\s*([^{}]+?)\s*\}\}""")
        val PM_USE = Regex("""\b(pm|postman)\s*[.\[]""")
        val BRU_USE = Regex("""\b(bru|req|res)\s*[.\[]|^\s*test\s*\(""", RegexOption.MULTILINE)
    }
}

/** An [HttpBridge] whose TLS trust policy can be set per request (script requests use the policy of the request being run). */
interface PolicyHttpBridge : HttpBridge { fun withPolicy(policy: lh.model.TlsPolicy?): HttpBridge }

/**
 * [HttpBridge] backed by a protocol engine: `fetch`, `lh.sendRequest`, `pm.sendRequest`, `bru.sendRequest` use the run's
 * HTTP engine, so cookies, proxy and TLS options are shared with the collection's own requests.
 */
class EngineHttpBridge(private val engine: ProtocolEngine, private val tls: lh.model.TlsPolicy? = null) : PolicyHttpBridge {
    /** The same bridge judging certificates by [policy] (the request being run); null keeps this bridge's own policy. */
    override fun withPolicy(policy: lh.model.TlsPolicy?): HttpBridge = if (policy == null) this else EngineHttpBridge(engine, policy)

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
        engine.execute(ResolvedRequest(Request(name = "script request", http = spec), emptyMap(), tls)).collect { e ->
            when (e) { is ExecEvent.Response -> response = e.response; is ExecEvent.Failed -> failure = e.error; else -> {} }
        }
        val r = response ?: throw IllegalStateException(failure ?: "no response from ${request.url}")
        return BridgeResponse(r.status, r.statusText, r.headers, r.body, (System.nanoTime() - started) / 1_000_000, request.url)
    }
}
