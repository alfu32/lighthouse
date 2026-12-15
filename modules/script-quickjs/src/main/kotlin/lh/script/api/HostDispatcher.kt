package lh.script.api

import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import lh.script.HostFunction
import lh.script.ScriptEngine

/** Per-run mutable state, looked up by the run token the JS bootstrap prepends to every host call. */
internal class RunState(val options: SessionOptions) {
    val cancelledTimers: MutableSet<Long> = ConcurrentHashMap.newKeySet()
    val liveTests = java.util.Collections.synchronizedList(ArrayList<TestOutcome>())
    @Volatile var closed = false
}

/**
 * Registers the `__lhh.*` host functions once per engine; sessions register their [RunState] under a token.
 * All functions are JSON in / JSON out (ADR-007). The first argument is always the run token.
 */
internal class HostDispatcher private constructor() {
    private val runs = ConcurrentHashMap<String, RunState>()
    private val tokens = AtomicLong()

    fun open(state: RunState): String = "r${tokens.incrementAndGet()}-${java.util.UUID.randomUUID()}".also { runs[it] = state }
    fun close(token: String) { runs.remove(token)?.closed = true }

    private fun state(args: JsonArray): RunState = runs[args[0].jsonPrimitive.content] ?: error("script run is no longer active")

    private fun reg(engine: ScriptEngine, name: String, body: suspend (RunState, JsonArray) -> JsonElement?) {
        engine.registerHostFunction("__lhh.$name", HostFunction { raw ->
            val args = Json.parseToJsonElement(raw).jsonArray
            body(state(args), args)?.toString() ?: ""
        })
    }

    private fun install(engine: ScriptEngine) {
        reg(engine, "sleep") { st, a ->
            val id = a[1].jsonPrimitive.long(); val ms = a[2].jsonPrimitive.long().coerceIn(0, 30_000)
            var left = ms
            while (left > 0 && id !in st.cancelledTimers && !st.closed) { val step = minOf(5L, left); delay(step); left -= step }
            null
        }
        reg(engine, "cancel") { st, a -> st.cancelledTimers += a[1].jsonPrimitive.long(); null }
        reg(engine, "report") { st, a ->
            val o = a[1].jsonObject
            st.liveTests += TestOutcome(o["name"]!!.jsonPrimitive.content, o["passed"]!!.jsonPrimitive.boolean, o["skipped"]?.jsonPrimitive?.booleanOrNull ?: false, o["error"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content)
            null
        }
        reg(engine, "http") { st, a ->
            val bridge = st.options.http ?: error("network access is not available in this context (no HttpBridge configured)")
            val o = a[1].jsonObject
            val url = o["url"]!!.jsonPrimitive.content
            require(url.startsWith("http://", true) || url.startsWith("https://", true)) { "only http(s) URLs are supported: $url" }
            val headers = (o["headers"] as? JsonArray).orEmpty().map { it.jsonArray[0].jsonPrimitive.content to it.jsonArray[1].jsonPrimitive.content }
            val body = o["bodyBase64"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.content?.let { Base64.getDecoder().decode(it) }
            val r = bridge.send(BridgeRequest(url, o["method"]?.jsonPrimitive?.content ?: "GET", headers, body, o["timeoutMs"]?.takeIf { it !is JsonNull }?.jsonPrimitive?.longOrNull, o["redirect"]?.jsonPrimitive?.content != "manual"))
            responseJson(r)
        }
        reg(engine, "runRequest") { st, a ->
            val runner = st.options.requestRunner ?: error("runRequest is not available in this context")
            responseJson(runner.run(a[1].jsonPrimitive.content))
        }
        reg(engine, "external") { st, a ->
            val resolver = st.options.externals ?: error("external variable references are not available in this context")
            resolver.resolve(a[1].jsonPrimitive.content)?.let { JsonPrimitive(it) } ?: JsonNull
        }
        reg(engine, "digest") { _, a ->
            val md = MessageDigest.getInstance(a[1].jsonPrimitive.content)
            JsonPrimitive(Base64.getEncoder().encodeToString(md.digest(Base64.getDecoder().decode(a[2].jsonPrimitive.content))))
        }
        reg(engine, "hmac") { _, a ->
            val alg = "Hmac" + a[1].jsonPrimitive.content.replace("-", "")
            val mac = Mac.getInstance(alg).apply { init(SecretKeySpec(Base64.getDecoder().decode(a[2].jsonPrimitive.content).let { if (it.isEmpty()) ByteArray(1) else it }, alg)) }
            JsonPrimitive(Base64.getEncoder().encodeToString(mac.doFinal(Base64.getDecoder().decode(a[3].jsonPrimitive.content))))
        }
    }

    private fun JsonPrimitive.long(): Long = longOrNull ?: content.toDouble().toLong()

    private fun responseJson(r: BridgeResponse): JsonElement = buildJsonObject {
        put("status", r.status); put("statusText", r.statusText); put("url", r.url); put("responseTime", r.responseTimeMs)
        put("bodyBase64", Base64.getEncoder().encodeToString(r.body))
        put("headers", buildJsonArray { r.headers.forEach { (k, v) -> add(buildJsonArray { add(JsonPrimitive(k)); add(JsonPrimitive(v)) }) } })
    }

    companion object {
        private val byEngine = java.util.WeakHashMap<ScriptEngine, HostDispatcher>()
        fun forEngine(engine: ScriptEngine): HostDispatcher = synchronized(byEngine) {
            byEngine.getOrPut(engine) { HostDispatcher().also { it.install(engine) } }
        }
    }
}
