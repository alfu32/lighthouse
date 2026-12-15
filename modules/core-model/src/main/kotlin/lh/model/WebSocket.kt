package lh.model

import kotlinx.serialization.Serializable

/** WebSocket request (FR-WS). Owned by the proto-ws stream; additive changes only. */
@Serializable
data class WebSocketSpec(
    val url: String,
    val headers: List<KeyValue> = emptyList(),
    val subprotocols: List<String> = emptyList(),
    val messages: List<WsMessage> = emptyList(),
    val autoReconnect: Boolean = false,
    /** One-shot (runner/CLI) run control: stop listening after this long without an inbound message; 0 = never. */
    val idleTimeoutMs: Long = 2000,
    /** One-shot run control: hard upper bound for the whole run (connect included). */
    val maxDurationMs: Long = 30_000,
    /** One-shot run control: stop as soon as this many inbound messages arrived (null = no limit). */
    val expectCount: Int? = null,
    /** Pause between the saved messages sent at start (ms). */
    val sendDelayMs: Long = 0,
    /** OkHttp keep-alive ping interval; 0 = off. Pongs are answered/consumed by the library and not surfaced. */
    val pingIntervalMs: Long = 0,
    /** Auto-reconnect: attempts before giving up, and the first backoff (doubles per attempt, capped at 30 s). */
    val reconnectMaxAttempts: Int = 3,
    val reconnectBackoffMs: Long = 500,
) : ProtocolSpec

@Serializable
data class WsMessage(val name: String = "", val payload: String, /** "text", "hex" or "base64" */ val encoding: String = "text")
