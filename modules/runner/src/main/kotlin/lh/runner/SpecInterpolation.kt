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
