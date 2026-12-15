package lh.exec

import kotlinx.coroutines.flow.Flow
import lh.model.Request

/** Resolved, interpolated request handed to an engine. Headers keep insertion order. */
data class ResolvedRequest(
    val request: Request,
    val variables: Map<String, String>,
    /** Effective TLS trust policy (resolved by the runner from user config + collection + folder + request); null = the engine's own default. */
    val tls: lh.model.TlsPolicy? = null,
)

data class HttpResponse(
    val status: Int,
    val statusText: String,
    val headers: List<Pair<String, String>>,
    val body: ByteArray,
    val timings: Timings,
    val sizeBytes: Long = body.size.toLong(),
    /** Set when the body was spilled to disk (large bodies); [body] then holds only a preview. */
    val bodyFile: String? = null,
    /** Redirect hops followed, in order (URL per hop). */
    val redirects: List<String> = emptyList(),
)

data class Timings(val dnsMs: Long = 0, val connectMs: Long = 0, val tlsMs: Long = 0, val ttfbMs: Long = 0, val totalMs: Long = 0)

/** The single contract GUI, CLI reporters and mock recorders consume (03 §5.2). */
sealed interface ExecEvent {
    data class Started(val requestName: String) : ExecEvent
    data class Sent(val bytes: Long) : ExecEvent
    data class Response(val response: HttpResponse) : ExecEvent
    data class Message(val direction: Direction, val payload: ByteArray, val atMs: Long) : ExecEvent
    data class Log(val level: String, val text: String) : ExecEvent
    data class TestResult(val name: String, val passed: Boolean, val message: String? = null) : ExecEvent
    data class Failed(
        val error: String,
        val cause: Throwable? = null,
        /** Set when the failure was a certificate/trust problem (see [TlsFailure]). */
        val tls: TlsFailure? = null,
    ) : ExecEvent
    data object Completed : ExecEvent
}

enum class Direction { OUT, IN }

enum class Capability { STREAMING, INTERACTIVE, SCRIPT_HOOKS, MOCKABLE }

/** Protocol plug-in discovered via ServiceLoader (FR-PROTO-01). */
interface ProtocolEngine {
    val id: String
    val capabilities: Set<Capability>
    fun execute(request: ResolvedRequest): Flow<ExecEvent>
}
