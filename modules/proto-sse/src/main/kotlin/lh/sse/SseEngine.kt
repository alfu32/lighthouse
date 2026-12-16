package lh.sse

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings

/**
 * Engine defaults. The headless engine must terminate by itself, so a run without explicit limits stops after
 * [limits].durationMs (30 s). GUI sessions ([SseSession]) default to unlimited.
 */
data class SseEngineConfig(val limits: SseLimits = SseLimits(durationMs = 30_000))

/**
 * `sse` protocol engine (FR-SSE). Registered via ServiceLoader with default config.
 *
 * ExecEvent mapping (stable contract for the runner/GUI/reporters):
 *  - `Started(name)`, then `Sent(bodyBytes)` per connection attempt.
 *  - `Response` — once, when the first connection answers: status, headers, `timings.ttfbMs`, **empty body** (the stream
 *    is delivered as Messages). Later reconnects emit a `Log("sse.connect", …)` instead. A non-200 status also yields
 *    a `Response` followed by `Failed`.
 *  - per event: `Log(level = "sse.event", text = <JSON {"seq":1,"type":"message","id":"42"|null}>)` immediately
 *    followed by `Message(IN, <data as UTF-8>, atMs)`. Use [SseEventLog.parse] to read the Log. `atMs` = ms since start.
 *  - `Log("sse.comment", text)` for `:comment` lines, `Log("sse.retry", "<ms>")`, `Log("sse.reconnect", …)`,
 *    `Log("warn", …)` for warnings, `Log("info", …)` for connecting/closing notes.
 *  - Terminal: `Completed` (after a `Log("info", "closed: <REASON> …")`) or `Failed(error)`. Flow completion follows.
 */
class SseEngine(val config: SseEngineConfig = SseEngineConfig(), private val client: SseClient = SseClient()) : ProtocolEngine {
    override val id: String = "sse"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING, Capability.MOCKABLE)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
        emit(ExecEvent.Started(request.request.name))
        val spec = request.request.sse
        if (spec == null) { emit(ExecEvent.Failed("Request '${request.request.name}' has no sse section")); return@flow }
        var firstResponse = true
        try {
            client.stream(spec, SseLimits.of(spec, config.limits), request.tls).collect { s ->
                when (s) {
                    is SseSignal.Connecting -> emit(ExecEvent.Log("info", "connecting (attempt ${s.attempt}) ${spec.method.uppercase()} ${s.url}" +
                        (s.lastEventId?.let { " Last-Event-ID=$it" } ?: "")))
                    is SseSignal.Sent -> emit(ExecEvent.Sent(s.bytes))
                    is SseSignal.Opened -> if (firstResponse) {
                        firstResponse = false
                        emit(ExecEvent.Response(HttpResponse(s.status, s.statusText, s.headers, ByteArray(0), Timings(ttfbMs = s.ttfbMs, totalMs = s.ttfbMs), exchanges = s.exchanges)))
                    } else emit(ExecEvent.Log("sse.connect", "attempt ${s.attempt}: HTTP ${s.status}"))
                    is SseSignal.Event -> {
                        emit(ExecEvent.Log(SseEventLog.LEVEL, SseEventLog.format(s.event)))
                        emit(ExecEvent.Message(Direction.IN, s.event.data.toByteArray(Charsets.UTF_8), s.event.atMs, buildMap { put("type", "event"); put("event", s.event.type); s.event.id?.let { put("id", it) } }))
                    }
                    is SseSignal.Comment -> emit(ExecEvent.Log("sse.comment", s.text))
                    is SseSignal.RetryChanged -> emit(ExecEvent.Log("sse.retry", s.ms.toString()))
                    is SseSignal.Warning -> emit(ExecEvent.Log("warn", s.text))
                    is SseSignal.Reconnecting -> emit(ExecEvent.Log("sse.reconnect", "attempt ${s.attempt} in ${s.delayMs} ms (${s.reason})" +
                        (s.lastEventId?.let { ", Last-Event-ID=$it" } ?: "")))
                    is SseSignal.Closed -> { emit(ExecEvent.Log("info", "closed: ${s.reason} — ${s.detail}")); emit(ExecEvent.Completed) }
                    is SseSignal.Failed -> emit(ExecEvent.Failed(s.error, s.cause, s.tls, s.exchanges))
                }
            }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Throwable) {
            emit(ExecEvent.Failed(SseClient.describe(e), e))
        }
    }
}

/** Encodes/decodes the structured metadata that accompanies each `Message` (see [SseEngine]). */
object SseEventLog {
    const val LEVEL = "sse.event"

    data class Meta(val seq: Long, val type: String, val id: String?)

    fun format(e: SseEvent): String = buildJsonObject {
        put("seq", e.seq); put("type", e.type)
        if (e.id == null) put("id", JsonNull) else put("id", e.id)
    }.toString()

    fun parse(text: String): Meta? = runCatching {
        val o = Json.parseToJsonElement(text) as JsonObject
        Meta(o.getValue("seq").jsonPrimitive.longOrNull!!, o.getValue("type").jsonPrimitive.content,
            (o["id"] as? JsonPrimitive)?.contentOrNull)
    }.getOrNull()

    /**
     * Rebuilds events from an engine's ExecEvent stream (Log+Message pairs) — handy for assertions on recordings.
     * Input should be in emission order.
     */
    fun collect(events: List<ExecEvent>): List<SseEvent> {
        val out = ArrayList<SseEvent>()
        var meta: Meta? = null
        for (e in events) when {
            e is ExecEvent.Log && e.level == LEVEL -> meta = parse(e.text)
            e is ExecEvent.Message && e.direction == Direction.IN && meta != null -> {
                out += SseEvent(meta.seq, meta.type, e.payload.toString(Charsets.UTF_8), meta.id, e.atMs); meta = null
            }
        }
        return out
    }
}
