package lh.app.vm

import lh.exec.Exchange
import lh.exec.ReceivedHead
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction

/**
 * What the Request tab shows (no Swing): the exchanges of one send as raw HTTP text. Secrets are masked unless [reveal] is on
 * (session-only: a new response starts with it off) and the runner kept the originals.
 */
class SentRequestView(
    private val exchanges: List<Exchange>,
    /** Why there is no response (or no request); shown when nothing went out. */
    val failure: String? = null,
) {
    var reveal: Boolean = false
    /** Index into [exchanges] of the hop shown; [ALL] shows every hop stacked. Defaults to the last hop. */
    var selected: Int = (exchanges.size - 1).coerceAtLeast(0)

    val sent: Boolean get() = exchanges.isNotEmpty()
    val hops: Int get() = exchanges.size
    /** Whether "Reveal secrets" can show anything more than what is displayed. */
    val canReveal: Boolean get() = exchanges.any { it.unmasked != null && it.unmasked != it.copy(unmasked = null) }

    /** Entries of the hop selector: `1: GET /a → 302`, ..., then `All`. */
    fun hopLabels(): List<String> = exchanges.map { x ->
        val q = x.request
        "${x.index}: ${q.method} ${target(q.url)} → ${x.response?.status ?: "no response"}"
    }

    private fun shown(x: Exchange): Exchange = if (reveal) x.unmasked ?: x else x

    fun text(): String {
        if (!sent) return notSent()
        return if (selected == ALL) exchanges.joinToString("\n\n") { section(shown(it), exchanges.size > 1) } else section(shown(exchanges[selected.coerceIn(exchanges.indices)]), false)
    }

    fun notSent(): String = "The request was not sent." + (failure?.takeIf { it.isNotBlank() }?.let { "\n\nReason: $it" } ?: "")

    private fun section(x: Exchange, titled: Boolean): String = buildString {
        if (titled) append("### Exchange ${x.index}\n\n")
        append(requestText(x)); append("\n\n")
        val r = x.response
        if (r != null) append(responseHead(r)) else append("(no response received${x.error?.let { ": $it" }.orEmpty()})")
        if (x.notes.isNotEmpty()) { append("\n\n"); append(x.notes.joinToString("\n") { "# Note: $it" }) }
    }

    /** One exchange as the client wrote it: request line, headers, blank line, body. */
    fun requestText(x: Exchange): String = buildString {
        val q = x.request
        append("${q.method} ${target(q.url)} ${q.httpVersion}\n")
        q.headers.forEach { (k, v) -> append("$k: $v\n") }
        append("\n")
        append(bodyText(x))
    }

    private fun bodyText(x: Exchange): String {
        val q = x.request
        if (q.bodySize == 0L) return ""
        val text = try {
            Charsets.UTF_8.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT).decode(ByteBuffer.wrap(q.body)).toString()
        } catch (e: CharacterCodingException) { null }
        // a body cut in the middle of a multi-byte character still reads as text
            ?: if (q.bodyTruncated) String(q.body, Charsets.UTF_8) else null
        return text?.let { if (q.bodyTruncated && q.body.size < q.bodySize) "$it\n… (showing the first ${q.body.size} of ${q.bodySize} bytes)" else it }
            ?: "<${q.bodySize} bytes of binary data>"
    }

    /** The request body of the displayed hop (the last one when all are shown) as bytes, its Content-Type and its full size; null when it had none. */
    fun requestBody(): Triple<ByteArray, String?, Long>? {
        if (!sent) return null
        val q = shown(exchanges[(if (selected == ALL) exchanges.lastIndex else selected).coerceIn(exchanges.indices)]).request
        if (q.bodySize == 0L) return null
        return Triple(q.body, q.headers.firstOrNull { it.first.equals("Content-Type", true) }?.second, q.bodySize)
    }

    private fun responseHead(r: ReceivedHead): String = buildString {
        append("${r.httpVersion} ${r.status} ${r.statusText}".trimEnd()); append("\n")
        r.headers.forEach { (k, v) -> append("$k: $v\n") }
    }.trimEnd('\n')

    /** The displayed hop as a request the cURL snippet generator renders (the values that were sent, masked as shown). */
    fun curl(snippets: lh.codegen.Snippets = lh.codegen.Snippets()): String {
        val x = shown(exchanges.getOrNull(selected.takeIf { it != ALL } ?: exchanges.lastIndex) ?: return notSent())
        val q = x.request
        val skip = setOf("host", "content-length", "connection", "transfer-encoding")
        val headers = q.headers.filter { it.first.lowercase() !in skip }.map { KeyValue(it.first, it.second) }
        val text = bodyText(x).takeIf { q.bodySize > 0 && !it.startsWith("<") }
        val ct = q.headers.firstOrNull { it.first.equals("Content-Type", true) }?.second
        val request = Request(
            name = "sent", http = HttpSpec(method = q.method, url = q.url, headers = headers, body = if (text != null) Body.Text(ct.orEmpty(), text.substringBefore("\n… (showing")) else Body.None),
        )
        return snippets.render(request, "curl", lh.codegen.SnippetOptions(includeSecrets = true)) +
            if (q.bodyTruncated) "\n# the body was cut: only the first ${q.body.size} of ${q.bodySize} bytes are shown" else ""
    }

    /** One line per hop for the Console tab. */
    fun consoleLines(): List<String> = exchanges.flatMap { x ->
        val q = x.request
        listOf("→ ${x.index}: ${q.method} ${q.url} ${q.httpVersion} → ${x.response?.let { "${it.status} ${it.statusText}".trim() } ?: "no response${x.error?.let { e -> " ($e)" }.orEmpty()}"}") +
            x.notes.map { "   note: $it" }
    }

    companion object {
        const val ALL = -1
        fun target(url: String): String = runCatching { java.net.URI(url).let { it.rawPath.orEmpty().ifEmpty { "/" } + (it.rawQuery?.let { q -> "?$q" } ?: "") } }.getOrDefault(url)
    }
}
