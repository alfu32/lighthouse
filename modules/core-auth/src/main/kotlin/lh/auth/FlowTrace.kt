package lh.auth

import java.time.Clock
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class TraceEntry(
    val atMs: Long, val kind: String, val method: String? = null, val url: String? = null,
    val status: Int? = null, val headers: List<Pair<String, String>> = emptyList(), val body: String? = null,
)

/** Redacts secrets from traces so they can be copied/shared (FR-OAUTH-11, NFR-06). */
object Redactor {
    const val MASK = "[REDACTED]"
    private val secretKeys = setOf(
        "client_secret", "code", "code_verifier", "password", "refresh_token", "access_token", "id_token", "assertion",
        "client_assertion", "device_code", "subject_token", "actor_token", "token", "id_token_hint",
    )
    private val secretHeaders = setOf("authorization", "proxy-authorization", "cookie", "set-cookie", "x-amz-security-token")
    private val json = Json

    fun header(name: String, value: String) = if (name.lowercase() in secretHeaders) MASK else value

    fun url(url: String): String {
        val q = url.indexOf('?')
        if (q < 0) return url
        val frag = url.indexOf('#', q).takeIf { it >= 0 } ?: url.length
        val query = Form.decode(url.substring(q + 1, frag)).joinToString("&") { (k, v) ->
            "${Form.enc(k)}=${if (k.lowercase() in secretKeys) MASK else Form.enc(v)}"
        }
        return url.substring(0, q + 1) + query + url.substring(frag)
    }

    fun body(body: String?): String? {
        if (body.isNullOrBlank()) return body
        val parsed = runCatching { json.parseToJsonElement(body) }.getOrNull()
        if (parsed is JsonObject || parsed is JsonArray) return redactJson(parsed).toString()
        val form = Form.decode(body)
        if (form.isNotEmpty() && body.contains('=')) {
            return form.joinToString("&") { (k, v) -> "${Form.enc(k)}=${if (k.lowercase() in secretKeys) MASK else Form.enc(v)}" }
        }
        return body
    }

    private fun redactJson(e: JsonElement): JsonElement = when (e) {
        is JsonObject -> JsonObject(e.mapValues { (k, v) -> if (k.lowercase() in secretKeys && v is JsonPrimitive) JsonPrimitive(MASK) else redactJson(v) })
        is JsonArray -> JsonArray(e.map(::redactJson))
        else -> e
    }
}

/** Records every exchange of an OAuth flow, already redacted. Thread-safe. */
class FlowTrace(private val clock: Clock = Clock.systemUTC()) {
    private val list = CopyOnWriteArrayList<TraceEntry>()
    val entries: List<TraceEntry> get() = list.toList()

    fun note(text: String) { list += TraceEntry(clock.millis(), "note", body = Redactor.body(text)) }
    fun request(r: TokenHttpRequest) {
        list += TraceEntry(clock.millis(), "request", r.method, Redactor.url(r.url), headers = r.headers.map { it.first to Redactor.header(it.first, it.second) }, body = Redactor.body(r.body))
    }
    fun response(url: String, r: TokenHttpResponse) {
        list += TraceEntry(clock.millis(), "response", url = Redactor.url(url), status = r.status, headers = r.headers.map { it.first to Redactor.header(it.first, it.second) }, body = Redactor.body(r.body))
    }

    fun toText(): String = entries.joinToString("\n\n") { e ->
        buildString {
            append("[${e.kind}] ")
            if (e.kind == "request") append("${e.method} ${e.url}") else if (e.kind == "response") append("${e.status} ${e.url}")
            e.headers.forEach { append("\n  ${it.first}: ${it.second}") }
            e.body?.let { append("\n  ").append(it) }
        }
    }
}

/** Decorator recording all calls into [trace]. */
class TracingHttp(private val delegate: TokenHttp, val trace: FlowTrace) : TokenHttp {
    override suspend fun send(request: TokenHttpRequest): TokenHttpResponse {
        trace.request(request)
        val resp = delegate.send(request)
        trace.response(request.url, resp)
        return resp
    }
}
