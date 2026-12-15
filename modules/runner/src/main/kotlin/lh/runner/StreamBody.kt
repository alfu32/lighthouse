package lh.runner

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import lh.vars.Redactor
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.Base64

/** Helpers for the frames of streaming protocols (WebSocket, SSE, subscriptions, gRPC streams, raw sockets). */
internal object StreamBody {
    private val json = Json

    /**
     * Frames received from a stream, kept for the response body, scripts and assertions. Bounded so a long or chatty stream cannot
     * exhaust memory: past [MAX_FRAMES] frames or [MAX_BYTES] bytes further frames are only counted in [dropped].
     */
    class Frames(private val maxFrames: Int = MAX_FRAMES, private val maxBytes: Long = MAX_BYTES) {
        val list = mutableListOf<ByteArray>()
        /** Every frame, both directions, with metadata (what `response.frames` shows); bounded like [list]. */
        val all = mutableListOf<lh.script.api.FrameView>()
        private var allBytes = 0L
        var dropped = 0; private set
        private var bytes = 0L
        fun record(direction: lh.exec.Direction, payload: ByteArray, atMs: Long, meta: Map<String, String>) {
            if (all.size >= maxFrames || allBytes + payload.size > maxBytes) return
            allBytes += payload.size
            val text = strictText(payload)
            val type = meta["type"] ?: if (text != null) "text" else "binary"
            all += lh.script.api.FrameView(
                all.size, if (direction == lh.exec.Direction.IN) "in" else "out", atMs, type, payload.size, meta["event"], meta["id"], meta,
                text, if (text == null) Base64.getEncoder().encodeToString(payload) else null,
            )
        }
        fun add(frame: ByteArray) {
            if (list.size >= maxFrames || bytes + frame.size > maxBytes) { dropped++; return }
            list += frame; bytes += frame.size
        }
    }

    const val MAX_FRAMES = 10_000
    const val MAX_BYTES = 16L shl 20

    private fun strictText(bytes: ByteArray): String? = runCatching {
        Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes)).toString()
    }.getOrNull()

    /** Masks secret values in a text frame; binary frames and frames without secrets are returned unchanged. */
    fun redact(payload: ByteArray, redactor: Redactor): ByteArray {
        val text = strictText(payload) ?: return payload
        val masked = redactor.redact(text)
        return if (masked == text) payload else masked.toByteArray(Charsets.UTF_8)
    }

    /**
     * The received frames as one JSON array: a frame that is valid JSON is embedded as that value, any other text becomes a
     * JSON string, binary frames become `"base64:<data>"`. Always an array, so `$[0]` addresses the first frame whatever the count.
     */
    fun asJsonArray(frames: List<ByteArray>): String = JsonArray(frames.map { f ->
        val text = strictText(f) ?: return@map JsonPrimitive("base64:" + Base64.getEncoder().encodeToString(f))
        asJson(text) ?: JsonPrimitive(text)
    }).toString()

    private val JSON_NUMBER = Regex("-?(0|[1-9][0-9]*)(\\.[0-9]+)?([eE][+-]?[0-9]+)?")

    /** [text] as a JSON value, or null when it is not strictly JSON (kotlinx accepts a bare word like `welcome` as an unquoted literal, which would corrupt the array). */
    private fun asJson(text: String): JsonElement? {
        val el = runCatching { json.parseToJsonElement(text.trim()) }.getOrNull() ?: return null
        if (el is JsonPrimitive && !el.isString) {
            val c = el.content
            if (c != "true" && c != "false" && c != "null" && !JSON_NUMBER.matches(c)) return null
        }
        return el
    }
}
