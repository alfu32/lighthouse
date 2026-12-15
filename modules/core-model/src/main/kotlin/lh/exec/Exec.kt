package lh.exec

import kotlinx.coroutines.flow.Flow
import lh.model.Request

/** Resolved, interpolated request handed to an engine. Headers keep insertion order. */
data class ResolvedRequest(
    val request: Request,
    val variables: Map<String, String>,
    /** Effective TLS trust policy (resolved by the runner from user config + collection + folder + request); null = the engine's own default. */
    val tls: lh.model.TlsPolicy? = null,
    /** `ai` conversation mode: computes tool results when no canned result matches (the runner backs it with `lh.ai.onToolCall` scripts). */
    val toolCalls: ToolCallHandler? = null,
)

/** Answers a tool call of an `ai` conversation: null = no answer. [console] lines of the script are forwarded to the log. */
fun interface ToolCallHandler { suspend fun handle(id: String, name: String, argumentsJson: String): ToolCallAnswer? }
data class ToolCallAnswer(val text: String, val isError: Boolean = false, val console: List<String> = emptyList())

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
    /**
     * Trailers (gRPC), kept separate for UIs. [headers] stays the merged view reports and assertions read: response headers
     * followed by these trailers, so the response headers alone are `headers.dropLast(trailers.size)` ([headersOnly]).
     */
    val trailers: List<Pair<String, String>> = emptyList(),
) {
    /** [headers] without the [trailers] appended at its end. */
    val headersOnly: List<Pair<String, String>> get() = if (trailers.isEmpty()) headers else headers.dropLast(trailers.size)
}

data class Timings(val dnsMs: Long = 0, val connectMs: Long = 0, val tlsMs: Long = 0, val ttfbMs: Long = 0, val totalMs: Long = 0)

/** The single contract GUI, CLI reporters and mock recorders consume (03 §5.2). */
sealed interface ExecEvent {
    data class Started(val requestName: String) : ExecEvent
    data class Sent(val bytes: Long) : ExecEvent
    data class Response(val response: HttpResponse) : ExecEvent
    data class Message(
        val direction: Direction, val payload: ByteArray, val atMs: Long,
        /** Frame metadata for scripts (`response.frames`): `type` (frame kind), `event` (SSE/Socket.IO event name), `id`, `topic`, `qos`... Engines add what they know. */
        val meta: Map<String, String> = emptyMap(),
    ) : ExecEvent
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
