package lh.mock

import lh.model.SessionSpec
import lh.session.ProtocolLibrary
import lh.session.ScriptedPeer
import lh.session.SessionResult
import java.net.BindException
import java.time.Instant
import javax.net.ssl.SSLContext

/**
 * A negotiation session in the server role (`role: server`) as a mock: [spec] runs, mirrored, against every client that
 * connects (TCP: concurrently; UDP: one conversation at a time). Every finished session becomes one entry of [log]
 * (method `SESSION`, path = the client's address, route = the state it ended in) so `lh mock logs` and the Mocks view show it.
 */
class SessionMockServer(
    private val host: String,
    private val requestedPort: Int,
    spec: SessionSpec,
    private val log: RequestLog,
    private val tls: SSLContext? = null,
) : MockHttpServer {
    private val resolved: SessionSpec = ProtocolLibrary.resolve(spec).copy(role = "server")
    private var peer: ScriptedPeer? = null

    override val port: Int get() = peer?.port ?: 0

    override fun start() {
        peer = try {
            ScriptedPeer(resolved, tls, requestedPort, host, onFinished = { remote, r -> record(remote, r) })
        } catch (e: BindException) { throw e }
    }

    private fun record(remote: String, r: SessionResult) {
        val preview = r.transcript.render().let { if (it.length > 4000) it.take(4000) + "\n..." else it }
        log.record(LogEntry(
            id = log.nextId(), time = Instant.now(), method = "SESSION", path = remote.removePrefix("/"), query = "", headers = emptyMap(),
            bodyPreview = preview, bodySize = (r.bytesIn + r.bytesOut).toInt(), matched = r.ok, route = r.endState.ifEmpty { null }, status = null, fault = null,
            durationMs = r.totalMs, note = r.error ?: "ok: ${r.framesIn} frame(s) in, ${r.framesOut} out",
        ))
    }

    override fun close() { runCatching { peer?.close() }; peer = null }

    companion object {
        /** True when the session needs a server certificate: implicit TLS or a STARTTLS upgrade step. */
        fun needsTls(spec: SessionSpec): Boolean {
            val s = ProtocolLibrary.resolve(spec)
            return s.transport.equals("tls", true) || s.states.any { st -> st.steps.any { it.op.equals("upgrade-tls", true) || it.op.equals("starttls", true) } }
        }
    }
}
