package lh.session

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.exec.Timings
import lh.model.SessionStep
import lh.tls.TlsErrors

/**
 * Protocol engine `session`: multistep negotiation sessions over TCP/TLS/UDP (FR-NEG) and the well-known protocol library (FR-STD).
 *
 * Events: `Started`, then per step `Log(debug, "[state/step] ...")`, `Message` for every payload sent and every frame received,
 * `Log(info)` on state transitions, `TestResult` for `assert` steps, a `Log(debug)` hexdump transcript, and a summary `Response`:
 * status 200, JSON body `{"ok":true,"state":"<last state>","steps":n,"variables":{...}}`, headers `x-session-*`
 * (`x-session-export-<name>` for exported variables, which the runner copies to the runtime scope). A failed session
 * (unexpected reply, timeout, `fail` step, connection error) ends with `Failed` instead of a response.
 */
class SessionEngine : ProtocolEngine {
    override val id: String = "session"
    override val capabilities: Set<Capability> = setOf(Capability.STREAMING)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = channelFlow {
        val out = this
        val req = request.request
        send(ExecEvent.Started(req.name))
        val raw = req.session
        if (raw == null) { send(ExecEvent.Failed("request '${req.name}' has protocol 'session' but no 'session' section")); return@channelFlow }
        val spec = try { ProtocolLibrary.resolve(raw).let { it.copy(tls = SessionInterpreter.withPolicy(it.tls, request.tls)) } } catch (e: Exception) {
            send(ExecEvent.Failed(e.message ?: "invalid session")); return@channelFlow
        }
        val listener = object : SessionListener {
            override fun onStep(state: String, index: Int, step: SessionStep, label: String) { out.trySendBlocking(ExecEvent.Log("debug", "[$state/$label] ${step.op}")) }
            override fun onMessage(direction: Direction, shown: ByteArray, atMs: Long, state: String, label: String, channel: String) {
                out.trySendBlocking(ExecEvent.Message(direction, shown, atMs))
            }
            override fun onLog(level: String, text: String) { out.trySendBlocking(ExecEvent.Log(level, text)) }
            override fun onTest(name: String, passed: Boolean, message: String?) { out.trySendBlocking(ExecEvent.TestResult(name, passed, message)) }
            override fun cancelled(): Boolean = !out.isActive
        }
        val r = withContext(Dispatchers.IO) { SessionInterpreter(spec, listener).run() }
        if (r.cancelled) return@channelFlow
        if (r.transcript.entries.isNotEmpty()) send(ExecEvent.Log("debug", r.transcript.render()))
        if (!r.ok) {
            val msg = "session failed: ${r.error}"
            val cause = r.cause
            send(if (cause != null && TlsErrors.failureOf(cause, r.host, r.port) != null) TlsErrors.failedEvent(cause, r.host, r.port, msg) else ExecEvent.Failed(msg, cause))
            return@channelFlow
        }
        send(ExecEvent.Sent(r.bytesOut))
        send(ExecEvent.Response(summary(r)))
        send(ExecEvent.Completed)
    }.buffer(Channel.UNLIMITED)

    companion object {
        fun body(r: SessionResult): String = buildJsonObject {
            put("ok", r.ok)
            put("state", r.endState)
            put("steps", r.steps)
            r.error?.let { put("error", it) }
            put("variables", JsonObject(r.variables.mapValues { JsonPrimitive(it.value) }))
        }.toString()

        fun summary(r: SessionResult): HttpResponse {
            val headers = ArrayList<Pair<String, String>>()
            headers += "content-type" to "application/json"
            headers += "x-session-state" to r.endState
            headers += "x-session-steps" to r.steps.toString()
            headers += "x-session-frames-in" to r.framesIn.toString()
            headers += "x-session-frames-out" to r.framesOut.toString()
            headers += "x-session-bytes-in" to r.bytesIn.toString()
            headers += "x-session-bytes-out" to r.bytesOut.toString()
            // header values must stay on one line; exported values with control characters are skipped
            r.exported.forEach { (k, v) -> if (v.none { it < ' ' } && k.all { it.isLetterOrDigit() || it in "._-" }) headers += "x-session-export-$k" to v }
            val body = body(r).toByteArray()
            return HttpResponse(200, "OK", headers, body, Timings(dnsMs = r.dnsMs, connectMs = r.connectMs, tlsMs = r.tlsMs, totalMs = r.totalMs), body.size.toLong())
        }
    }
}
