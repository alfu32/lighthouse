package lh.net

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import lh.exec.Capability
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.HttpResponse
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest

/**
 * Raw TCP/TLS/UDP engine (protocol id `net`, FR-NET-01..03, 05, 07..09).
 *
 * Event mapping for one request:
 *  1. `Started(name)`
 *  2. `Message(OUT, payload)` and `Sent(bytes)` if a payload was sent
 *  3. `Message(IN, frame)` per received frame (framer output; a trailing incomplete frame is delivered too, preceded by a warn Log)
 *  4. `Log("debug", transcript)`: byte exact hexdump of everything sent and received
 *  5. `Response(HttpResponse)` summary: `status` 200 "OK" when the termination rule was met (or idle/close ended normally),
 *     408 "Timeout" when the rule was not met before `timeoutMs`, 499 "Closed" when the peer closed or reset first;
 *     `body` = all received bytes; `headers` = x-net-* facts (remote, transport, terminated-by, frames, bytes-in/out);
 *     `timings`: dns/connect/tls, `ttfbMs` = send to first byte, `totalMs`.
 *  6. `TestResult` per assertion
 *  7. `Completed`, or `Failed` (no Completed) on connect/IO/validation/framing errors.
 */
class NetEngine : ProtocolEngine {
    override val id = "net"
    override val capabilities = setOf(Capability.STREAMING, Capability.MOCKABLE)

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = channelFlow {
        send(ExecEvent.Started(request.request.name))
        val spec = request.request.net
        if (spec == null) {
            send(ExecEvent.Failed("Request '${request.request.name}' has no net section"))
            return@channelFlow
        }
        val out = this
        val sink = object : NetSink {
            override fun onSent(bytes: ByteArray, atMs: Long) {
                out.trySendBlocking(ExecEvent.Message(Direction.OUT, bytes, atMs)); out.trySendBlocking(ExecEvent.Sent(bytes.size.toLong()))
            }
            override fun onFrame(frame: ByteArray, atMs: Long, partial: Boolean) { out.trySendBlocking(ExecEvent.Message(Direction.IN, frame, atMs)) }
            override fun onLog(level: String, text: String) { out.trySendBlocking(ExecEvent.Log(level, text)) }
            override fun cancelled() = !out.isActive
        }
        val result = try {
            withContext(Dispatchers.IO) { Exchange.run(spec, sink, ByteAssertions.requiredListenMs(spec.assertions), request.tls) }
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            send(lh.tls.TlsErrors.failedEvent(e, spec.tls.sni ?: spec.host, spec.portNumber, describe(e)))
            return@channelFlow
        }
        send(ExecEvent.Log("debug", "transcript (${result.transcript.entries.size} entries):\n" + result.transcript.render()))
        send(ExecEvent.Response(summary(result)))
        for (r in ByteAssertions.evaluate(spec.assertions, result)) send(ExecEvent.TestResult(r.name, r.passed, r.message))
        send(ExecEvent.Completed)
    }.buffer(Channel.UNLIMITED)

    private fun summary(r: NetResult): HttpResponse {
        val (status, text) = when {
            r.satisfied -> 200 to "OK"
            r.terminatedBy == "timeout" -> 408 to "Timeout"
            r.terminatedBy == "cancelled" -> 499 to "Cancelled"
            else -> 499 to "Closed"
        }
        return HttpResponse(
            status = status, statusText = "$text (${r.terminatedBy})",
            headers = listOf(
                "x-net-transport" to r.transport, "x-net-remote" to r.remote, "x-net-terminated-by" to r.terminatedBy,
                "x-net-frames" to r.frames.size.toString(), "x-net-bytes-in" to r.received.size.toString(), "x-net-bytes-out" to r.sent.size.toString(),
            ),
            body = r.received, timings = r.timings,
        )
    }

    private fun describe(e: Throwable): String = when (e) {
        is NetException, is IllegalArgumentException -> e.message ?: e.javaClass.simpleName
        else -> "${e.javaClass.simpleName}: ${e.message}"
    }
}
