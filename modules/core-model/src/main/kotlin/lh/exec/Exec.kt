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
    /** The collection is trusted for features that run code or touch files (SQL requests: `SqlSafety`); true for requests without a collection. Default: not trusted. */
    val sqlTrusted: Boolean = false,
    /** Folder of the collection the request belongs to (null: none). */
    val collectionDir: String? = null,
    /** Proxy decision for this request when its (trusted) collection overrides the app setting; null = the app-wide setting. */
    val proxy: lh.net.ProxyResolver? = null,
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
    /**
     * What actually went on the wire for this send: one [Exchange] per network exchange (every redirect hop, every Digest / NTLM
     * challenge round), in order. The engine delivers it raw; the runner delivers it with secrets masked.
     */
    val exchanges: List<Exchange> = emptyList(),
) {
    /** [headers] without the [trailers] appended at its end. */
    val headersOnly: List<Pair<String, String>> get() = if (trailers.isEmpty()) headers else headers.dropLast(trailers.size)
}

/** The request of one network exchange as it left the client: engine-added headers and cookies included, in wire order. */
data class SentRequest(
    val method: String,
    /** Full URL including the query. */
    val url: String,
    /** `HTTP/1.1`, `HTTP/2`, ... */
    val httpVersion: String,
    val headers: List<Pair<String, String>>,
    /** The first [Exchanges.BODY_CAP] bytes of the body as written (multipart file parts replaced by `<N bytes of name>` markers). */
    val body: ByteArray = ByteArray(0),
    /** Size of the body in bytes as sent (the real size, also when [body] is cut or file contents were replaced by markers). */
    val bodySize: Long = 0,
    val bodyTruncated: Boolean = false,
    /** The proxy this exchange went through (`host:port`), when one was used. */
    val via: String? = null,
) {
    override fun equals(other: Any?): Boolean = other is SentRequest && method == other.method && url == other.url && httpVersion == other.httpVersion &&
        headers == other.headers && body.contentEquals(other.body) && bodySize == other.bodySize && bodyTruncated == other.bodyTruncated && via == other.via
    override fun hashCode(): Int = (method + url + headers).hashCode() * 31 + body.contentHashCode()
}

/** Status line and headers of the response of one exchange (the body is not part of it). */
data class ReceivedHead(val httpVersion: String, val status: Int, val statusText: String, val headers: List<Pair<String, String>>)

/**
 * One request/response round trip on the wire. [response] is null when the request went out but no response head came back
 * (timeout, connection reset); [error] then says why.
 */
data class Exchange(
    val index: Int,
    val request: SentRequest,
    val response: ReceivedHead? = null,
    val error: String? = null,
    /**
     * The same exchange before masking. Set only by a runner asked to keep it (`RunOptions.keepUnmaskedExchanges`): the desktop's
     * "Reveal secrets". Reports, scripts and the CLI never read it.
     */
    val unmasked: Exchange? = null,
    /** What the client changed about the typed request, one sentence each (a header it dropped or replaced); shown with the sent request. */
    val notes: List<String> = emptyList(),
)

object Exchanges {
    const val BODY_CAP = 1024 * 1024
    /** Multipart file parts and file bodies up to this size are shown as sent; larger ones become a `<N bytes of name>` marker. */
    const val FILE_INLINE_CAP = 4096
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
        /** The exchanges that did go out before the failure (empty: the request was never sent). */
        val exchanges: List<Exchange> = emptyList(),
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
