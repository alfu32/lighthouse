package lh.sse

import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets

/**
 * Incremental, spec-compliant (WHATWG HTML "Server-sent events") event-stream parser.
 *
 * Feed it arbitrary byte slices exactly as they arrive from the socket: UTF-8 sequences, lines and `\r\n` pairs may
 * be split at any byte. One parser instance serves a whole run; call [reset] when a connection is re-established
 * (partial lines/events are dropped, [lastEventId], [retryMs] and the event sequence are kept).
 * Not thread-safe.
 */
class SseParser(
    private val maxEventChars: Int = DEFAULT_MAX_EVENT_CHARS,
    private val clock: () -> Long = { 0L },
) {
    private var decoder = newDecoder()
    private var carry = ByteArray(0)
    private val line = StringBuilder()
    private val data = StringBuilder()
    private var eventType = ""
    private var idBuffer: String? = null
    private var started = false
    private var pendingCr = false
    private var seq = 0L

    /** The stream's last event ID (what a reconnect must send as `Last-Event-ID`); null until the server sets one. */
    var lastEventId: String? = null
        private set

    /** Reconnection delay requested by the server via `retry:`, in ms; null if never sent. */
    var retryMs: Long? = null
        private set

    /** Seeds [lastEventId] (e.g. from a request's own `lastEventId`). */
    fun seedLastEventId(id: String?) { lastEventId = id; idBuffer = id }

    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size - offset): List<SseItem> {
        val out = ArrayList<SseItem>(2)
        if (length <= 0) return out
        val input = if (carry.isEmpty()) ByteBuffer.wrap(bytes, offset, length)
        else ByteBuffer.allocate(carry.size + length).put(carry).put(bytes, offset, length).flip()
        val chars = CharBuffer.allocate(input.remaining() + 1)
        decoder.decode(input, chars, false)               // leaves an incomplete trailing sequence in `input`
        carry = ByteArray(input.remaining()).also { input.get(it) }
        chars.flip()
        process(chars, out)
        return out
    }

    fun feed(text: String): List<SseItem> = feed(text.toByteArray(Charsets.UTF_8))

    /** A new connection starts: drop partial state, keep last event id / retry / sequence. */
    fun reset() {
        decoder = newDecoder(); carry = ByteArray(0)
        line.setLength(0); data.setLength(0); eventType = ""; idBuffer = lastEventId
        started = false; pendingCr = false
    }

    private fun process(cs: CharSequence, out: MutableList<SseItem>) {
        for (c in cs) {
            if (!started) { started = true; if (c == '﻿') continue }   // BOM only at the very start of a stream
            if (pendingCr) { pendingCr = false; if (c == '\n') continue }
            when (c) {
                '\r' -> { endLine(out); pendingCr = true }
                '\n' -> endLine(out)
                else -> { line.append(c); checkSize() }
            }
        }
    }

    private fun checkSize() {
        if (line.length + data.length > maxEventChars) throw SseProtocolException("event exceeds the limit of $maxEventChars characters")
    }

    private fun endLine(out: MutableList<SseItem>) {
        if (line.isEmpty()) { dispatch(out); return }
        val l = line.toString(); line.setLength(0)
        if (l[0] == ':') { out += SseItem.Comment(l.substring(1).removePrefix(" "), clock()); return }
        val colon = l.indexOf(':')
        val name: String
        var value: String
        if (colon < 0) { name = l; value = "" } else {
            name = l.substring(0, colon); value = l.substring(colon + 1)
            if (value.startsWith(" ")) value = value.substring(1)
        }
        when (name) {
            "event" -> eventType = value
            "data" -> { data.append(value).append('\n'); checkSize() }
            "id" -> if ('\u0000' !in value) idBuffer = value
            "retry" -> if (value.isNotEmpty() && value.all { it in '0'..'9' }) value.toLongOrNull()?.let { retryMs = it; out += SseItem.Retry(it) }
            else -> Unit                                            // unknown fields are ignored
        }
    }

    private fun dispatch(out: MutableList<SseItem>) {
        lastEventId = idBuffer                                      // updated even when no event is dispatched (id-only block)
        if (data.isEmpty()) { eventType = ""; return }              // no data field => nothing to dispatch
        val payload = data.substring(0, data.length - 1)            // drop the trailing LF added per data line
        val type = eventType.ifEmpty { "message" }
        data.setLength(0); eventType = ""
        out += SseItem.Event(SseEvent(++seq, type, payload, lastEventId, clock()))
    }

    companion object {
        const val DEFAULT_MAX_EVENT_CHARS = 16 shl 20
        private fun newDecoder() = StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(CodingErrorAction.REPLACE).onUnmappableCharacter(CodingErrorAction.REPLACE)
    }
}
