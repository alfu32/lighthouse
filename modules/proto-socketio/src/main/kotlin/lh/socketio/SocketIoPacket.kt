package lh.socketio

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.intOrNull
import java.util.Base64

class SocketIoProtocolException(message: String) : java.io.IOException(message)

/**
 * One Socket.IO packet (protocol v5, used by Socket.IO v3/v4; v4 of the protocol differs only in the CONNECT handshake).
 * Text form: `<type>[<attachments>-][<namespace>,][<ackId>][<json>]`, carried in an Engine.IO `message` (`4`) packet.
 */
data class SocketIoPacket(
    val type: Int,
    val namespace: String = "/",
    val data: JsonElement? = null,
    val id: Int? = null,
    val attachments: Int = 0,
) {
    fun encode(): String = buildString {
        append(type)
        if (type == BINARY_EVENT || type == BINARY_ACK) append(attachments).append('-')
        if (namespace != "/") append(namespace).append(',')
        if (id != null) append(id)
        if (data != null) append(data.toString())
    }

    companion object {
        const val CONNECT = 0; const val DISCONNECT = 1; const val EVENT = 2; const val ACK = 3; const val CONNECT_ERROR = 4
        const val BINARY_EVENT = 5; const val BINARY_ACK = 6

        fun decode(text: String): SocketIoPacket {
            if (text.isEmpty() || text[0] !in '0'..'6') throw SocketIoProtocolException("unknown Socket.IO packet type in '${text.take(20)}'")
            val type = text[0] - '0'
            var i = 1
            var attachments = 0
            if (type == BINARY_EVENT || type == BINARY_ACK) {
                val dash = text.indexOf('-', i)
                attachments = (if (dash > i) text.substring(i, dash).toIntOrNull() else null) ?: throw SocketIoProtocolException("binary packet without an attachment count")
                if (attachments !in 0..1000) throw SocketIoProtocolException("unreasonable attachment count $attachments")
                i = dash + 1
            }
            var ns = "/"
            if (i < text.length && text[i] == '/') {
                val comma = text.indexOf(',', i)
                if (comma < 0) { ns = text.substring(i); i = text.length } else { ns = text.substring(i, comma); i = comma + 1 }
            }
            val idStart = i
            while (i < text.length && text[i].isDigit()) i++
            val id = if (i > idStart) text.substring(idStart, i).toIntOrNull() ?: throw SocketIoProtocolException("ack id out of range") else null
            val data = if (i < text.length) try { Json.parseToJsonElement(text.substring(i)) } catch (e: Exception) { throw SocketIoProtocolException("packet payload is not JSON") } else null
            if ((type == EVENT || type == BINARY_EVENT) && ((data as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.isString != true) throw SocketIoProtocolException("event packet without an event name")
            if ((type == ACK || type == BINARY_ACK) && (data !is JsonArray || id == null)) throw SocketIoProtocolException("malformed ack packet")
            return SocketIoPacket(type, ns, data, id, attachments)
        }

        const val BASE64_PREFIX = "base64:"
        private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

        /** Replaces `{"_placeholder":true,"num":n}` by `"base64:<data>"` of attachment n (how binary arguments are shown in frames). */
        fun inline(e: JsonElement, attachments: List<ByteArray>): JsonElement = when (e) {
            is JsonObject -> {
                val num = (e["num"] as? JsonPrimitive)?.intOrNull
                if ((e["_placeholder"] as? JsonPrimitive)?.booleanOrNull == true && num != null) {
                    attachments.getOrNull(num)?.let { JsonPrimitive(BASE64_PREFIX + Base64.getEncoder().encodeToString(it)) } ?: JsonNull
                } else JsonObject(e.mapValues { inline(it.value, attachments) })
            }
            is JsonArray -> JsonArray(e.map { inline(it, attachments) })
            else -> e
        }

        fun placeholder(num: Int): JsonObject = JsonObject(mapOf("_placeholder" to JsonPrimitive(true), "num" to JsonPrimitive(num)))

        /**
         * Arguments written in a request file: blank = none, a JSON array = its elements, any other JSON value = that single
         * argument, anything else = one string argument.
         */
        fun parseArgs(text: String): List<JsonElement> {
            val t = text.trim()
            if (t.isEmpty()) return emptyList()
            val looksJson = t[0] in "[{\"-0123456789" || t == "true" || t == "false" || t == "null"
            val el = (if (looksJson) runCatching { Json.parseToJsonElement(t) }.getOrNull() else null) ?: return listOf(JsonPrimitive(text))
            // kotlinx accepts a bare word such as `12abc` as an unquoted literal: only real JSON scalars count.
            if (el is JsonPrimitive && !el.isString && t != "true" && t != "false" && t != "null" && !JSON_NUMBER.matches(t)) return listOf(JsonPrimitive(text))
            return if (el is JsonArray) el.toList() else listOf(el)
        }
    }
}
