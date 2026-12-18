package lh.runner

import lh.exec.Exchange
import lh.exec.ReceivedHead
import lh.exec.SentRequest
import lh.vars.Redactor
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/** Masks the secrets of the exchanges an engine reports (sent request and response head) with the run's [Redactor]. */
object ExchangeMasking {
    /** Masked copy of [ex]; with [keepRaw] the original travels along in [Exchange.unmasked] (the desktop's "Reveal secrets"). */
    fun mask(ex: Exchange, r: Redactor, keepRaw: Boolean): Exchange {
        val q = ex.request
        val body = maskBody(q.body, r)
        val request = SentRequest(
            q.method, r.redact(q.url), q.httpVersion, q.headers.map { (k, v) -> k to r.redactHeader(k, v) },
            body, q.bodySize, q.bodyTruncated, q.via,
        )
        val head = ex.response?.let { h -> ReceivedHead(h.httpVersion, h.status, h.statusText, h.headers.map { (k, v) -> k to r.redactHeader(k, v) }) }
        return Exchange(ex.index, request, head, ex.error?.let(r::redact), if (keepRaw) ex.copy(unmasked = null) else null, ex.notes.map(r::redact))
    }

    fun mask(list: List<Exchange>, r: Redactor, keepRaw: Boolean): List<Exchange> = list.map { mask(it, r, keepRaw) }

    /** Text bodies are redacted as text; bodies that are not valid UTF-8 (binary uploads) are left as they are. */
    private fun maskBody(b: ByteArray, r: Redactor): ByteArray {
        if (b.isEmpty()) return b
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(java.nio.ByteBuffer.wrap(b)).toString()
        } catch (e: CharacterCodingException) { return b }
        val out = r.redact(text)
        return if (out == text) b else out.toByteArray(Charsets.UTF_8)
    }
}
