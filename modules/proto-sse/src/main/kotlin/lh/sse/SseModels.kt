package lh.sse

/**
 * One dispatched server-sent event.
 *
 * [id] is the stream's *last event ID* at dispatch time (it persists across events until the server changes it),
 * `null` if the server never sent an `id:` field, `""` if it reset it. [atMs] is milliseconds since the stream
 * started (monotonic clock). [seq] counts dispatched events from 1 across reconnections.
 */
data class SseEvent(val seq: Long, val type: String, val data: String, val id: String?, val atMs: Long)

/** Things the incremental parser reports. */
sealed interface SseItem {
    data class Event(val event: SseEvent) : SseItem
    /** A `:comment` line (often a keep-alive). [text] is what follows the colon, minus one leading space. */
    data class Comment(val text: String, val atMs: Long) : SseItem
    /** A valid `retry:` field. */
    data class Retry(val ms: Long) : SseItem
}

enum class CloseReason {
    /** Server closed the stream and auto-reconnect is off. */
    STREAM_ENDED,
    /** The request's / engine's event limit was reached. */
    MAX_EVENTS,
    /** The request's / engine's duration limit was reached. */
    DURATION,
    /** The reconnection limit was reached. */
    MAX_RECONNECTS,
    /** Server answered HTTP 204: it asks the client not to reconnect. */
    NO_CONTENT,
    /** The consumer stopped the stream ([SseSession.stop]). */
    CANCELLED,
}

/** Structured signals of a stream; the engine maps them onto `ExecEvent`, the GUI session consumes them directly. */
sealed interface SseSignal {
    data class Connecting(val attempt: Int, val url: String, val lastEventId: String?) : SseSignal
    data class Sent(val bytes: Long) : SseSignal
    data class Opened(val attempt: Int, val status: Int, val statusText: String, val headers: List<Pair<String, String>>, val ttfbMs: Long, /** The handshake as it went on the wire. */ val exchanges: List<lh.exec.Exchange> = emptyList()) : SseSignal
    data class Event(val event: SseEvent) : SseSignal
    data class Comment(val text: String, val atMs: Long) : SseSignal
    data class RetryChanged(val ms: Long) : SseSignal
    data class Warning(val text: String) : SseSignal
    data class Reconnecting(val attempt: Int, val delayMs: Long, val lastEventId: String?, val reason: String) : SseSignal
    /** Terminal, successful end. */
    data class Closed(val reason: CloseReason, val detail: String) : SseSignal
    /** Terminal, failed end. */
    /** [tls] is set when the server's certificate was not trusted (FR-TLS-04). */
    data class Failed(val error: String, val cause: Throwable? = null, val tls: lh.exec.TlsFailure? = null, val exchanges: List<lh.exec.Exchange> = emptyList()) : SseSignal
}

/** Connection state for UIs ([SseSession.state]). */
sealed interface SseState {
    data object Idle : SseState
    data class Connecting(val attempt: Int) : SseState
    data class Open(val attempt: Int, val status: Int) : SseState
    data class Reconnecting(val attempt: Int, val delayMs: Long) : SseState
    data class Closed(val reason: CloseReason, val detail: String) : SseState
    /** [tls] is set when the server's certificate was not trusted (FR-TLS-04). */
    data class Failed(val error: String, val tls: lh.exec.TlsFailure? = null) : SseState
}

class SseProtocolException(message: String) : RuntimeException(message)
