package lh.mock

import java.nio.file.Files
import java.nio.file.Path
import java.time.Clock
import java.time.Instant
import java.util.Random
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import lh.script.ScriptEngine
import lh.script.ScriptInput
import lh.script.ScriptLimits

/**
 * The brain of one mock: matches requests against routes, renders responses, runs JS handlers and
 * owns the mutable mock state (key/value, scenarios, sequences, counters). Transport-agnostic: it is
 * a [WireHandler], so any [MockHttpServer] can drive it.
 */
class MockRuntime(
    def: MockDef,
    private val baseDir: Path,
    private val scriptEngine: ScriptEngine? = null,
    val log: RequestLog = RequestLog(),
    private val clock: Clock = Clock.systemUTC(),
    private val random: Random = Random(),
    private val handlerLimits: ScriptLimits = ScriptLimits(timeoutMs = 5_000),
) : WireHandler {
    @Volatile private var compiled: CompiledMock = CompiledMock.compile(def)
    private val kv = ConcurrentHashMap<String, JsonElement>()
    private val scenarios = ConcurrentHashMap<String, String>()
    private val counters = ConcurrentHashMap<String, AtomicLong>()
    private val scenarioLock = Any()

    val definition: MockDef get() = compiled.def
    val routeCount: Int get() = compiled.routes.size

    init { def.state.forEach { (k, v) -> kv[k] = JsonPrimitive(v) } }

    /** Hot reload: swap routes atomically; existing state is kept, new initial keys are added. */
    fun swap(def: MockDef) {
        compiled = CompiledMock.compile(def)
        def.state.forEach { (k, v) -> kv.putIfAbsent(k, JsonPrimitive(v)) }
    }

    /** Clears state, scenarios, counters and sequence cursors back to the definition's initial values. */
    fun reset() {
        val d = compiled.def
        kv.clear(); scenarios.clear(); counters.clear()
        d.state.forEach { (k, v) -> kv[k] = JsonPrimitive(v) }
        compiled.routes.forEach { it.sequenceCursor.set(0) }
    }

    fun stateSnapshot(): Map<String, JsonElement> = kv.toMap()
    fun scenarioSnapshot(): Map<String, String> = scenarios.toMap()

    private class Outcome(val reply: WireReply, val route: CompiledRoute?, val matched: Boolean, val note: String? = null)

    override fun handle(req: WireRequest): WireReply {
        val t0 = System.nanoTime()
        val view = RequestView.from(req)
        val mock = compiled
        val outcome = try { dispatch(view, mock) } catch (t: Throwable) {
            Outcome(jsonReply(500, """{"error":"mock engine failure","message":${JsonPrimitive(t.message ?: t.javaClass.name)}}"""), null, false, "internal error: ${t.message ?: t.javaClass.name}")
        }
        val r = outcome.reply
        log.record(LogEntry(
            id = log.nextId(), time = Instant.now(clock), method = view.method, path = view.path, query = view.rawQuery,
            headers = view.headers, bodyPreview = view.bodyText.take(4096), bodySize = view.body.size,
            matched = outcome.matched, route = outcome.route?.label,
            status = (r as? WireReply.Response)?.status, fault = (r as? WireReply.Fault)?.kind,
            durationMs = (System.nanoTime() - t0) / 1_000_000, note = outcome.note,
            body = view.body.copyOf(minOf(view.body.size, LogEntry.BODY_BYTES_CAP)), contentType = view.headers.entries.firstOrNull { it.key.equals("Content-Type", true) }?.value,
        ))
        return r
    }

    private fun dispatch(view: RequestView, mock: CompiledMock): Outcome {
        for (route in mock.routes) {
            val params = route.match(view) ?: continue
            if (!enterScenario(route)) continue
            view.pathParams = params
            return execute(route, view)
        }
        val fb = mock.def.fallback
        if (fb != null) return Outcome(respond(fb, view), null, false, "fallback")
        val body = buildJsonObject {
            put("error", "no mock route matched")
            put("method", view.method)
            put("path", view.path)
            put("mock", mock.def.name)
        }
        return Outcome(jsonReply(404, body.toString()), null, false, "unmatched")
    }

    private fun enterScenario(route: CompiledRoute): Boolean {
        val sc = route.def.scenario ?: return true
        synchronized(scenarioLock) {
            val cur = scenarios.getOrDefault(sc.name, INITIAL_SCENARIO_STATE)
            if (cur != sc.requiredState) return false
            sc.newState?.let { scenarios[sc.name] = it }
            return true
        }
    }

    private fun ctx(view: RequestView?) = TemplateContext(
        request = view,
        state = { k -> kv[k]?.let(JsonPathLite::asString) },
        scenario = { n -> scenarios[n] ?: if (compiled.def.routes.any { it.scenario?.name == n }) INITIAL_SCENARIO_STATE else null },
        counter = { n -> counters.computeIfAbsent(n) { AtomicLong() }.incrementAndGet() },
        random = random, clock = clock,
    )

    private fun execute(route: CompiledRoute, view: RequestView): Outcome {
        val tctx = ctx(view)
        route.def.set.forEach { (k, v) -> kv[k] = JsonPrimitive(Templates.render(v, tctx)) }
        val def = route.def
        if (def.handler != null || def.handlerFile != null) return runHandler(route, view)
        val rd = def.response ?: def.responses.let { list ->
            val n = route.sequenceCursor.getAndIncrement()
            when (def.sequence) {
                SequenceMode.LAST -> list[minOf(n, list.size - 1)]
                SequenceMode.CYCLE -> list[n % list.size]
            }
        }
        return Outcome(respond(rd, view, tctx), route, true)
    }

    // ---- static / templated responses ----

    private fun respond(rd: ResponseDef, view: RequestView, tctx: TemplateContext = ctx(view)): WireReply {
        delay(rd.delayMs, rd.delayMaxMs)
        rd.fault?.let { return WireReply.Fault(it, rd.faultTimeoutMs) }
        val bytes: ByteArray = when {
            rd.bodyFile != null -> {
                val f = resolveFile(rd.bodyFile)
                val raw = Files.readAllBytes(f)
                if (rd.template) Templates.render(String(raw, Charsets.UTF_8), tctx).toByteArray(Charsets.UTF_8) else raw
            }
            rd.body != null -> (if (rd.template) Templates.render(rd.body, tctx) else rd.body).toByteArray(Charsets.UTF_8)
            else -> ByteArray(0)
        }
        val headers = rd.headers.map { (k, v) -> k to (if (rd.template) Templates.render(v, tctx) else v) }
        return WireReply.Response(rd.status, withContentType(headers, bytes), bytes)
    }

    private fun resolveFile(rel: String): Path {
        val base = baseDir.toAbsolutePath().normalize()
        val p = base.resolve(rel).normalize()
        require(p.startsWith(base)) { "file '$rel' escapes the mock directory" }
        return p
    }

    private fun withContentType(headers: List<Pair<String, String>>, body: ByteArray): List<Pair<String, String>> {
        if (body.isEmpty() || headers.any { it.first.equals("content-type", true) }) return headers
        val head = String(body, 0, minOf(body.size, 64), Charsets.UTF_8).trimStart()
        val ct = when {
            head.startsWith("{") || head.startsWith("[") -> "application/json"
            head.startsWith("<?xml") -> "application/xml"
            head.startsWith("<!") || head.startsWith("<html", true) -> "text/html; charset=utf-8"
            else -> "text/plain; charset=utf-8"
        }
        return headers + ("Content-Type" to ct)
    }

    private fun delay(min: Long, max: Long?) {
        val ms = if (max != null && max > min) min + (random.nextDouble() * (max - min + 1)).toLong() else min
        if (ms > 0) try { Thread.sleep(ms) } catch (_: InterruptedException) { Thread.currentThread().interrupt() }
    }

    private fun jsonReply(status: Int, body: String) =
        WireReply.Response(status, listOf("Content-Type" to "application/json"), body.toByteArray(Charsets.UTF_8))

    // ---- JS handlers (FR-MOCK-04) ----

    private fun runHandler(route: CompiledRoute, view: RequestView): Outcome {
        val engine = scriptEngine
            ?: return Outcome(jsonReply(501, """{"error":"route has a JS handler but no script engine is configured"}"""), route, true, "no script engine")
        val src = route.def.handler ?: Files.readString(resolveFile(route.def.handlerFile!!))
        val bindings = buildJsonObject {
            put("req", requestJson(view))
            put("state", JsonObject(kv.toMap()))
            put("scenarios", JsonObject(scenarios.mapValues { JsonPrimitive(it.value) }))
            put("route", route.id)
            put("mock", compiled.def.name)
        }
        val result = runBlocking { engine.run(ScriptInput(wrap(src), "handler:${route.id}", bindings.toString(), handlerLimits)) }
        val consoleNote = result.console.takeIf { it.isNotEmpty() }?.joinToString(" | ")
        if (!result.ok) {
            val msg = result.errorMessage ?: "unknown error"
            val body = buildJsonObject { put("error", "mock handler failed"); put("route", route.id); put("message", msg); result.stack?.let { put("stack", it) } }
            return Outcome(jsonReply(500, body.toString()), route, true, "handler error: $msg")
        }
        val out = result.resultJson?.let { Json.parseToJsonElement(it) as? JsonObject } ?: JsonObject(emptyMap())
        (out["writes"] as? JsonObject)?.forEach { (k, v) -> kv[k] = v }
        val resp = out["response"]
        if (resp == null || resp is JsonNull) return Outcome(WireReply.Response(204, emptyList(), ByteArray(0)), route, true, consoleNote)
        return Outcome(handlerReply(resp), route, true, consoleNote)
    }

    private fun handlerReply(resp: JsonElement): WireReply {
        if (resp !is JsonObject) return stringReply(200, emptyList(), resp)
        val fault = (resp["fault"] as? JsonPrimitive)?.contentOrNull?.let { f -> FaultKind.entries.firstOrNull { it.name.equals(f, true) } }
        val delayMs = (resp["delayMs"] as? JsonPrimitive)?.longOrNull ?: 0
        delay(delayMs, null)
        if (fault != null) return WireReply.Fault(fault, (resp["faultTimeoutMs"] as? JsonPrimitive)?.longOrNull ?: 60_000)
        val status = (resp["status"] as? JsonPrimitive)?.intOrNull ?: 200
        val headers = (resp["headers"] as? JsonObject)?.map { (k, v) -> k to JsonPathLite.asString(v) }.orEmpty()
        return stringReply(status, headers, resp["body"])
    }

    private fun stringReply(status: Int, headers: List<Pair<String, String>>, body: JsonElement?): WireReply {
        val (bytes, extra) = when {
            body == null || body is JsonNull -> ByteArray(0) to emptyList()
            body is JsonPrimitive && body.isString -> body.content.toByteArray(Charsets.UTF_8) to emptyList()
            body is JsonPrimitive -> body.content.toByteArray(Charsets.UTF_8) to emptyList()
            else -> body.toString().toByteArray(Charsets.UTF_8) to listOf("Content-Type" to "application/json")
        }
        val merged = if (headers.any { it.first.equals("content-type", true) }) headers else headers + extra
        return WireReply.Response(status, withContentType(merged, bytes), bytes)
    }

    private fun requestJson(v: RequestView): JsonObject = buildJsonObject {
        put("method", v.method)
        put("url", v.target)
        put("path", v.path)
        put("query", JsonObject(v.query.mapValues { JsonPrimitive(it.value.firstOrNull() ?: "") }))
        put("queryAll", JsonObject(v.query.mapValues { e -> JsonArray(e.value.map { JsonPrimitive(it) }) }))
        put("headers", JsonObject(v.headers.mapValues { JsonPrimitive(it.value) }))
        put("pathParams", JsonObject(v.pathParams.mapValues { JsonPrimitive(it.value) }))
        put("body", v.bodyText)
        put("json", v.json ?: JsonNull)
        put("remote", v.remote)
    }

    /** `handler` is a single function expression; the wrapper gives it a synchronous `ctx.state` (snapshot in, writes out). */
    private fun wrap(handler: String): String = """
(async () => {
  const req = bindings.req;
  const __state = Object.assign({}, bindings.state);
  const __writes = {};
  const __rnd = (a, b) => { a = a === undefined ? 0 : a; b = b === undefined ? 1000000 : b; return a + Math.floor(Math.random() * (b - a + 1)); };
  const ctx = {
    state: {
      get: (k) => __state[k],
      set: (k, v) => { __state[k] = v; __writes[k] = v; return v; },
      all: () => Object.assign({}, __state),
    },
    params: req.pathParams, route: bindings.route, mock: bindings.mock, scenarios: bindings.scenarios,
    random: { int: __rnd, uuid: () => 'xxxxxxxx-xxxx-4xxx-yxxx-xxxxxxxxxxxx'.replace(/[xy]/g, c => { const r = Math.random() * 16 | 0; return (c === 'x' ? r : (r & 3 | 8)).toString(16); }) },
    now: () => new Date().toISOString(),
  };
  const __handler = (
$handler
  );
  const __response = await __handler(req, ctx);
  return { response: __response === undefined ? null : __response, writes: __writes };
})()
"""

    companion object {
        const val INITIAL_SCENARIO_STATE = "Started"
    }
}
