package lh.model

import kotlinx.serialization.Serializable

/**
 * Socket.IO request (FR-SIO): Engine.IO v4 transport + Socket.IO v4/v5 packets. Owned by proto-socketio; additive changes only.
 *
 * One-shot run: connect to [namespace] (with [auth]), emit [emits] in order, collect events until a stop condition
 * ([expectCount] events, [idleTimeoutMs] of silence, [maxDurationMs]), then disconnect.
 */
@Serializable
data class SocketIoSpec(
    /** `http(s)://host[:port]` or `ws(s)://…`; a path in the URL is ignored in favour of [path]. */
    val url: String,
    /** Engine.IO endpoint path. */
    val path: String = "/socket.io/",
    val namespace: String = "/",
    /** JSON object sent with the namespace CONNECT packet (`{"token":"…"}`); blank = none. */
    val auth: String = "",
    val headers: List<KeyValue> = emptyList(),
    /** Extra query parameters on the Engine.IO handshake URL. */
    val query: List<KeyValue> = emptyList(),
    /** "websocket" (default) or "polling" (HTTP long-polling handshake, then upgrade to WebSocket). */
    val transport: String = "websocket",
    val emits: List<SocketIoEmit> = emptyList(),
    /** Event names to report; empty = every event. */
    val listen: List<String> = emptyList(),
    val idleTimeoutMs: Long = 2000,
    val maxDurationMs: Long = 30_000,
    /** Stop after this many reported events (acks are not counted). */
    val expectCount: Int? = null,
    val sendDelayMs: Long = 0,
    val autoReconnect: Boolean = false,
    val reconnectMaxAttempts: Int = 3,
    val reconnectBackoffMs: Long = 500,
    val connectTimeoutMs: Long = 10_000,
) : ProtocolSpec

@Serializable
data class SocketIoEmit(
    val event: String,
    /** JSON array of arguments (`["hi", {"a":1}]`); a JSON value that is not an array is sent as the single argument; blank = no arguments. */
    val args: String = "",
    /** Binary attachments appended as extra arguments (base64 each). */
    val binary: List<String> = emptyList(),
    /** Ask for an acknowledgement and wait up to [ackTimeoutMs] for it. */
    val ack: Boolean = false,
    val ackTimeoutMs: Long = 5000,
)
