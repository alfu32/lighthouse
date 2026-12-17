package lh.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.ProducerScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings
import lh.model.AiSpec
import lh.model.TlsPolicy
import lh.sse.SseItem
import lh.sse.SseParser
import lh.tls.TlsErrors
import lh.tls.TlsTrust
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * `ai` protocol engine (FR-AI): one LLM request, or a short conversation when the spec has canned `toolResults`.
 *
 * ExecEvent mapping:
 *  - `Started`; per model call `Log("info", "turn n: POST <url>")`, `Sent(bytes)` and `Message(OUT, <request body JSON>)`.
 *    The API key travels in a header and is never part of an event.
 *  - streaming: one `Message(IN, <text delta>)` per text delta.
 *  - intermediate turns of a conversation: `Log("ai.turn", <normalized JSON of that turn>)`.
 *  - `Log("ai.normalized", <JSON>)` then `Response`: the provider's HTTP status and headers plus the synthetic header
 *    `lh-ai` (the same normalized JSON); the body is the provider's raw JSON of the last model message (for a stream: the
 *    message reassembled into the provider's non-streaming shape). `timings.ttfbMs` is the time to the first text delta
 *    when streaming.
 *  - a non-2xx answer is a `Response` like any HTTP error (assert on `status`); `lh-ai` then carries `error`.
 *  - terminal: `Completed`, or `Failed` for transport errors, an error event inside a stream, or an unusable spec.
 */
class AiEngine(private val clientFactory: ((ResolvedRequest) -> OkHttpClient)? = null) : ProtocolEngine {
    constructor() : this(null)

    override val id: String = "ai"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING, Capability.SCRIPT_HOOKS)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = channelFlow {
        send(ExecEvent.Started(request.request.name))
        val spec = request.request.ai
        if (spec == null) { send(ExecEvent.Failed("Request '${request.request.name}' has no ai section")); return@channelFlow }
        val current = AtomicReference<Call?>()
        val canceller = launch { try { awaitCancellation() } finally { current.get()?.cancel() } }
        val out = this
        val own = clientFactory == null
        var client: OkHttpClient? = null
        val wire = lh.http.ExchangeLog() // every turn's POST as it went on the wire
        val terminal: ExecEvent = try {
            val base = clientFactory?.invoke(request) ?: defaultClient(request.tls)
            client = base.newBuilder().addNetworkInterceptor(lh.http.ExchangeInterceptor()).readTimeout(spec.timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS)
                .callTimeout(if (spec.stream) 0 else spec.timeoutMs.coerceAtLeast(0), TimeUnit.MILLISECONDS).build()
            runInterruptible(Dispatchers.IO) { converse(spec, client, out, current, request.toolCalls, wire) }
        } catch (e: CancellationException) {
            throw e
        } catch (e: IllegalArgumentException) {
            ExecEvent.Failed("ai: ${e.message}", e)
        } catch (e: AiStreamError) {
            ExecEvent.Failed("ai: ${e.message}", e)
        } catch (e: Throwable) {
            val u = runCatching { Adapter.of(spec.provider).url(spec).toHttpUrlOrNull() }.getOrNull()
            TlsErrors.failedEvent(e, u?.host, u?.port ?: -1, "ai: ${describe(e)}")
        } finally {
            canceller.cancel()
            if (own) client?.let { it.dispatcher.executorService.shutdown(); it.connectionPool.evictAll() }
        }
        send(if (terminal is ExecEvent.Failed) terminal.copy(exchanges = snap(spec, wire)) else terminal)
    }.buffer(Channel.UNLIMITED)

    private fun converse(spec: AiSpec, client: OkHttpClient, out: ProducerScope<ExecEvent>, current: AtomicReference<Call?>, toolHook: lh.exec.ToolCallHandler? = null, wire: lh.http.ExchangeLog = lh.http.ExchangeLog()): ExecEvent {
        val adapter = Adapter.of(spec.provider)
        val url = adapter.url(spec)
        require(url.toHttpUrlOrNull() != null) { "invalid URL '$url' (ai.baseUrl + ai.path)" }
        if (adapter !== RawAdapter) require(spec.model.isNotBlank() || spec.extraBody.contains("\"model\"")) { "ai.model is empty" }
        adapter.warnings(spec).forEach { out.trySend(ExecEvent.Log("warn", it)) }
        val conversation = adapter.initial(spec)
        val t0 = System.nanoTime()
        fun ms() = (System.nanoTime() - t0) / 1_000_000
        var turn = 0
        var total = AiUsage()
        val allCalls = ArrayList<AiToolCall>()
        var ttft: Long? = null

        while (true) {
            turn++
            val body = adapter.body(spec, conversation).toString()
            val bytes = body.toByteArray(Charsets.UTF_8)
            out.trySend(ExecEvent.Log("info", "turn $turn: POST $url"))
            out.trySend(ExecEvent.Sent(bytes.size.toLong())); out.trySend(ExecEvent.Message(Direction.OUT, bytes, ms()))
            val rb = Request.Builder().url(url).post(bytes.toRequestBody(JSON)).tag(lh.http.ExchangeLog::class.java, wire)
            if (spec.stream) rb.header("Accept", "text/event-stream")
            adapter.headers(spec).forEach { (k, v) -> rb.header(k, v) }
            val call = client.newCall(rb.build()); current.set(call)
            call.execute().use { r ->
                val ttfb = ms()
                val headers = r.headers.map { it.first to it.second }
                if (!r.isSuccessful) {
                    val text = r.body.string()
                    val err = runCatching { aiJson.parseToJsonElement(text) as? JsonObject }.getOrNull()
                    val n = AiNormalized(adapter.id, AiMessageResult(null, null, "", "", emptyList(), "error", null, AiUsage()), turn, allCalls, total, ms(), ttft, spec.stream,
                        error = buildJsonObject {
                            put("status", r.code)
                            val e = err?.obj("error")
                            put("type", e?.str("type") ?: e?.str("status") ?: e?.str("code")); put("message", e?.str("message") ?: err?.str("message") ?: err?.str("error") ?: text.take(500))
                        })
                    return finish(out, n, r.code, r.message, headers, text, ttfb, ms(), snap(spec, wire))
                }
                val (raw: JsonObject?, text: String) = if (spec.stream && r.header("Content-Type").orEmpty().startsWith("text/event-stream", true)) {
                    val asm = adapter.assembler()
                    val parser = SseParser()
                    val src = r.body.source(); val buf = ByteArray(8192)
                    while (true) {
                        val n = src.read(buf); if (n < 0) break
                        for (item in parser.feed(buf, 0, n)) if (item is SseItem.Event) {
                            val delta = asm.feed(item.event.type, item.event.data)
                            if (!delta.isNullOrEmpty()) {
                                if (ttft == null) ttft = ms()
                                out.trySend(ExecEvent.Message(Direction.IN, delta.toByteArray(Charsets.UTF_8), ms()))
                            }
                        }
                    }
                    if (!asm.done) out.trySend(ExecEvent.Log("warn", "the stream ended without the provider's end-of-message marker; the result may be incomplete"))
                    asm.result().let { it to it.toString() }
                } else {
                    val t = r.body.string()
                    (runCatching { aiJson.parseToJsonElement(t) as? JsonObject }.getOrNull()) to t
                }
                if (raw == null && adapter !== RawAdapter) throw IllegalArgumentException("the provider answered HTTP ${r.code} with a body that is not a JSON object: ${text.take(200)}")
                val msg = if (raw != null) adapter.normalize(raw) else Normalizer.byShape(text)
                total += msg.usage
                allCalls += msg.toolCalls
                val normalized = AiNormalized(adapter.id, msg, turn, allCalls.toList(), total, ms(), ttft, spec.stream)

                // Conversation mode: answer the model's tool calls from the canned results and ask again.
                if (raw != null && msg.stopReason == "tool_use" && msg.toolCalls.isNotEmpty() && (spec.toolResults.isNotEmpty() || toolHook != null) && adapter !== RawAdapter) {
                    fun canned(c: AiToolCall) = spec.toolResults[c.name] ?: spec.toolResults["*"]
                    val missing = msg.toolCalls.filter { canned(it) == null }.map { it.name }.distinct()
                    when {
                        toolHook == null && missing.isNotEmpty() -> out.trySend(ExecEvent.Log("info", "no canned result for tool(s) ${missing.joinToString()}; the conversation stops here"))
                        turn >= spec.maxTurns -> out.trySend(ExecEvent.Log("warn", "maxTurns (${spec.maxTurns}) reached while the model still asks for tools"))
                        else -> {
                            // canned results first; the script hook (lh.ai.onToolCall) answers the rest
                            val outcomes = msg.toolCalls.map { c ->
                                val text = canned(c)
                                if (text != null) { if (text.startsWith(ERROR_PREFIX)) ToolOutcome(c, text.removePrefix(ERROR_PREFIX).trimStart(), true) else ToolOutcome(c, text) }
                                else kotlinx.coroutines.runBlocking { toolHook!!.handle(c.id, c.name, c.argumentsRaw) }?.let { a ->
                                    a.console.forEach { line -> out.trySend(ExecEvent.Log("console", line)) }
                                    out.trySend(ExecEvent.Log("info", "tool ${c.name}: result computed by lh.ai.onToolCall${if (a.isError) " (failed)" else ""}"))
                                    ToolOutcome(c, a.text, a.isError)
                                }
                            }
                            val unanswered = msg.toolCalls.filterIndexed { i, _ -> outcomes[i] == null }.map { it.name }.distinct()
                            if (unanswered.isNotEmpty()) out.trySend(ExecEvent.Log("info", "no canned result and no lh.ai.onToolCall result for tool(s) ${unanswered.joinToString()}; the conversation stops here"))
                            else {
                                out.trySend(ExecEvent.Log("ai.turn", normalized.toJson().toString()))
                                adapter.appendTurn(conversation, raw, outcomes.filterNotNull())
                                return@use null
                            }
                        }
                    }
                }
                return finish(out, normalized, r.code, r.message, headers, text, ttft ?: ttfb, ms(), snap(spec, wire))
            }
        }
    }

    /** The exchanges so far with the provider key masked: the engine never lets it into an event (the runner masks the rest). */
    private fun snap(spec: AiSpec, wire: lh.http.ExchangeLog): List<lh.exec.Exchange> {
        val r = lh.vars.Redactor(listOf(spec.apiKey))
        return wire.snapshot().map { x ->
            val q = x.request
            x.copy(
                request = q.copy(url = r.redact(q.url), headers = q.headers.map { (k, v) -> k to r.redactHeader(k, v) }, body = r.redact(String(q.body, Charsets.UTF_8)).toByteArray(Charsets.UTF_8)),
                response = x.response?.let { h -> h.copy(headers = h.headers.map { (k, v) -> k to r.redactHeader(k, v) }) },
            )
        }
    }

    private fun finish(out: ProducerScope<ExecEvent>, n: AiNormalized, status: Int, statusText: String, headers: List<Pair<String, String>>, body: String, ttfb: Long, totalMs: Long, wire: List<lh.exec.Exchange>): ExecEvent {
        val json = n.toJson().toString()
        out.trySend(ExecEvent.Log(AiNormalized.LOG_LEVEL, json))
        out.trySend(ExecEvent.Response(HttpResponse(status, statusText.ifEmpty { if (status in 200..299) "OK" else "" },
            headers.filterNot { it.first.equals(AiNormalized.HEADER, true) } + (AiNormalized.HEADER to json), body.toByteArray(Charsets.UTF_8), Timings(ttfbMs = ttfb, totalMs = totalMs), exchanges = wire)))
        return ExecEvent.Completed
    }

    companion object {
        /** A canned tool result starting with this is sent back as a failed tool call. */
        const val ERROR_PREFIX = "ERROR:"
        private val JSON = "application/json".toMediaType()

        fun defaultClient(tls: TlsPolicy?): OkHttpClient {
            val ctx = TlsTrust.cached(tls ?: TlsPolicy.DEFAULT)
            return OkHttpClient.Builder().also { lh.http.applyResolver(it, lh.net.ProxyContext.resolver) }.connectTimeout(30, TimeUnit.SECONDS)
                .sslSocketFactory(ctx.socketFactory, ctx.trustManager).hostnameVerifier(ctx.hostnameVerifier)
                .retryOnConnectionFailure(false).build()
        }

        internal fun describe(e: Throwable): String = when (e) {
            is java.net.UnknownHostException -> "unknown host: ${e.message}"
            is java.net.ConnectException -> "connection failed: ${e.message ?: "refused"}"
            is java.net.SocketTimeoutException, is java.io.InterruptedIOException -> "timed out: ${e.message ?: ""}".trim()
            else -> e.message?.let { "${e::class.simpleName}: $it" } ?: (e::class.simpleName ?: e.toString())
        }
    }
}

