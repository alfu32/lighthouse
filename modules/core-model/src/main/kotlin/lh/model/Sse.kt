package lh.model

import kotlinx.serialization.Serializable

/** Server-Sent Events request (FR-SSE). Owned by the proto-sse stream; additive changes only. */
@Serializable
data class SseSpec(
    val url: String,
    val method: String = "GET",
    val headers: List<KeyValue> = emptyList(),
    val body: Body = Body.None,
    val lastEventId: String? = null,
    val autoReconnect: Boolean = true,
    /** Stop (successfully) after this many events; null = engine default (unbounded unless the engine says otherwise). */
    val maxEvents: Int? = null,
    /** Stop (successfully) after this many milliseconds; null = engine default (the CLI engine defaults to 30 s). */
    val durationMs: Long? = null,
    /** Maximum reconnection attempts after the first connection; null = unlimited when [autoReconnect]. */
    val maxReconnects: Int? = null,
) : ProtocolSpec
