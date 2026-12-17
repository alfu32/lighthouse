package lh.runner

import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import lh.model.GraphQlSpec
import lh.model.GrpcSpec
import lh.model.NetSpec
import lh.model.Request
import lh.model.SseSpec
import lh.model.WebSocketSpec

/**
 * `{{var}}` interpolation for the protocol specs that have no dedicated runner path (everything except HTTP):
 * every string leaf of the spec is interpolated, numbers and booleans are untouched. Because specs are plain
 * serializable data this needs no per-field code, so new spec fields are interpolated automatically.
 */
internal object SpecInterpolation {
    private val json = Json { ignoreUnknownKeys = true }

    fun interpolate(r: Request, i: (String) -> String): Request = when (r.protocol) {
        "graphql" -> r.graphql?.let { r.copy(graphql = map(GraphQlSpec.serializer(), it, i)) }
        "grpc" -> r.grpc?.let { r.copy(grpc = map(GrpcSpec.serializer(), it, i)) }
        "websocket" -> r.websocket?.let { r.copy(websocket = map(WebSocketSpec.serializer(), it, i)) }
        "sse" -> r.sse?.let { r.copy(sse = map(SseSpec.serializer(), it, i)) }
        "net" -> r.net?.let { r.copy(net = map(NetSpec.serializer(), it, i)) }
        "session" -> r.session?.let { r.copy(session = map(lh.model.SessionSpec.serializer(), it, i)) }
        "socketio" -> r.socketio?.let { r.copy(socketio = map(lh.model.SocketIoSpec.serializer(), it, i)) }
        "soap" -> r.soap?.let { r.copy(soap = map(lh.model.SoapSpec.serializer(), it, i)) }
        "mqtt" -> r.mqtt?.let { r.copy(mqtt = map(lh.model.MqttSpec.serializer(), it, i)) }
        "mcp" -> r.mcp?.let { r.copy(mcp = map(lh.model.McpSpec.serializer(), it, i)) }
        "sql" -> r.sql?.let { r.copy(sql = map(lh.model.SqlSpec.serializer(), it, i)) }
        "ai" -> r.ai?.let { r.copy(ai = map(lh.model.AiSpec.serializer(), it, i)) }
        else -> null
    } ?: r

    private fun <T> map(ser: KSerializer<T>, v: T, i: (String) -> String): T =
        json.decodeFromJsonElement(ser, walk(json.encodeToJsonElement(ser, v), i))

    private fun walk(e: JsonElement, i: (String) -> String): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { (_, v) -> walk(v, i) })
        is JsonArray -> JsonArray(e.map { walk(it, i) })
        is JsonPrimitive -> if (e.isString) JsonPrimitive(i(e.content)) else e
    }
}
