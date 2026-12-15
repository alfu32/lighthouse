package lh.model

import kotlinx.serialization.Serializable

/**
 * MQTT request (FR-MQTT): MQTT 3.1.1 or 5.0 over TCP, TLS or WebSocket. Owned by proto-mqtt; additive changes only.
 *
 * One-shot run: connect, perform [actions] in order, keep receiving until a stop condition ([expectCount] received
 * messages, [idleTimeoutMs] of silence after the last action, [maxDurationMs]), then disconnect.
 */
@Serializable
data class MqttSpec(
    /** `mqtt://host[:1883]`, `mqtts://host[:8883]`, `ws://host/path` or `wss://host/path`. */
    val url: String,
    /** "3.1.1" or "5". */
    val version: String = "3.1.1",
    /** Blank = generated (`lh-<random>`). */
    val clientId: String = "",
    /** Clean session (3.1.1) / clean start (5). */
    val cleanStart: Boolean = true,
    val keepAliveSeconds: Int = 60,
    val username: String = "",
    val password: String = "",
    val will: MqttWill? = null,
    /** v5 CONNECT properties. */
    val sessionExpirySeconds: Long? = null,
    val receiveMaximum: Int? = null,
    val userProperties: List<KeyValue> = emptyList(),
    /** HTTP headers of the WebSocket upgrade (ws/wss only). */
    val headers: List<KeyValue> = emptyList(),
    val actions: List<MqttAction> = emptyList(),
    val idleTimeoutMs: Long = 2000,
    val maxDurationMs: Long = 30_000,
    /** Stop after this many received PUBLISH messages. */
    val expectCount: Int? = null,
    val connectTimeoutMs: Long = 10_000,
) : ProtocolSpec

@Serializable
data class MqttWill(
    val topic: String,
    val payload: String = "",
    val qos: Int = 0,
    val retain: Boolean = false,
)

/** [type]: `subscribe` | `publish` | `unsubscribe` | `wait` (pause [waitMs]). */
@Serializable
data class MqttAction(
    val type: String,
    /** Topic (publish) or topic filter (subscribe/unsubscribe; `+` and `#` wildcards). */
    val topic: String = "",
    val payload: String = "",
    /** "text", "hex" or "base64". */
    val payloadEncoding: String = "text",
    val qos: Int = 0,
    val retain: Boolean = false,
    val waitMs: Long = 0,
    /** v5 PUBLISH properties. */
    val contentType: String? = null,
    val responseTopic: String? = null,
    val userProperties: List<KeyValue> = emptyList(),
)
