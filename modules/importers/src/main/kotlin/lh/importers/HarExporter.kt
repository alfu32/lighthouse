package lh.importers

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import lh.model.AuthSpec
import lh.model.Body
import lh.model.Environment
import lh.model.KeyValue
import lh.model.Request
import java.net.URLDecoder
import java.util.Base64

/** What goes into the HAR: [env] resolves `{{variables}}` (secret ones only with [includeSecrets]); null leaves them as written. */
data class HarExportOptions(
    val env: Environment? = null,
    val includeSecrets: Boolean = false,
    /** `startedDateTime` of every entry (a HAR needs one; requests were not sent, so it is a fixed stamp). */
    val started: String = "1970-01-01T00:00:00.000Z",
)

/**
 * HAR 1.2 writer: each HTTP request becomes an entry; each saved example becomes the response of one entry of that request
 * (a request without examples gets one entry with an empty response, status 0). Other protocols are reported and skipped.
 * Literal secrets (auth fields, `Authorization`/`Cookie`-like headers) are left out unless [HarExportOptions.includeSecrets].
 */
object HarExporter {
    private val pretty = Json { prettyPrint = true; prettyPrintIndent = "  " }
    private val REF = Regex("""\{\{\s*([^{}]+?)\s*\}\}""")
    private val SENSITIVE_HEADERS = setOf("authorization", "proxy-authorization", "cookie", "x-api-key", "x-auth-token")

    fun export(c: ImportedCollection, options: HarExportOptions = HarExportOptions()): Exported {
        val d = Diagnostics()
        val scope = LinkedHashMap<String, String>()
        if (options.env != null) {
            c.root.vars.filter { it.enabled && !it.secret }.forEach { scope[it.key] = it.value }
            options.env.vars.filter { it.enabled && (!it.secret || options.includeSecrets) }.forEach { scope[it.key] = it.value }
            if (options.includeSecrets) c.root.vars.filter { it.enabled && it.secret }.forEach { scope.putIfAbsent(it.key, it.value) }
        }
        fun resolve(s: String): String {
            if (scope.isEmpty() || "{{" !in s) return s
            var cur = s
            repeat(5) { val next = REF.replace(cur) { m -> scope[m.groupValues[1]] ?: m.value }; if (next == cur) return cur; cur = next }
            return cur
        }
        val entries = ArrayList<JsonElement>()
        var skippedProtocols = 0
        fun walk(items: List<ImportedItem>): Unit = items.forEach { i ->
            when (i) {
                is ImportedFolder -> walk(i.items)
                is ImportedRequest -> {
                    val r = i.request
                    if (r.http == null) { d.warn(r.name, "protocol '${r.protocol}' has no HAR representation; skipped"); skippedProtocols++; return@forEach }
                    val req = request(r, options, d, ::resolve)
                    val examples = i.examples.ifEmpty { listOf(null) }
                    examples.forEach { ex -> entries += entry(r, req, ex, options, ::resolve) }
                }
            }
        }
        walk(c.root.items)
        val log = buildJsonObject {
            put("log", buildJsonObject {
                put("version", "1.2")
                put("creator", buildJsonObject { put("name", "Lighthouse"); put("version", "1") })
                put("entries", buildJsonArray { entries.forEach { add(it) } })
            })
        }
        if (!options.includeSecrets) d.info(c.name, "literal secrets (auth credentials, Authorization/Cookie headers) were left out; pass --include-secrets to write them")
        return Exported(pretty.encodeToString(JsonElement.serializer(), log) + "\n", d.toList())
    }

    private class Req(val method: String, val url: String, val headers: List<KeyValue>, val query: List<KeyValue>, val body: Body)

    private fun isLiteral(v: String) = v.isNotEmpty() && "{{" !in v

    private fun request(r: Request, o: HarExportOptions, d: Diagnostics, resolve: (String) -> String): Req {
        val http = r.http!!
        val headers = http.headers.filter { it.enabled }.map { KeyValue(it.key, resolve(it.value)) }.toMutableList()
        val query = http.query.filter { it.enabled }.map { KeyValue(resolve(it.key), resolve(it.value)) }.toMutableList()
        fun secret(field: String, value: String): String? {
            val v = resolve(value)
            if (isLiteral(v) && !o.includeSecrets) { d.warn(r.name, "auth $field is a literal secret and was left out (use a variable or --include-secrets)"); return null }
            return v
        }
        when (val a = r.auth) {
            is AuthSpec.Basic -> secret("password", a.password)?.let { headers += KeyValue("Authorization", "Basic " + Base64.getEncoder().encodeToString("${resolve(a.username)}:$it".toByteArray())) }
            is AuthSpec.Bearer -> secret("token", a.token)?.let { headers += KeyValue("Authorization", "Bearer $it") }
            is AuthSpec.ApiKey -> secret("value", a.value)?.let { if (a.location == "query") query += KeyValue(a.name, it) else headers += KeyValue(a.name, it) }
            AuthSpec.Inherit, AuthSpec.NoAuth -> {}
            else -> d.warn(r.name, "${a::class.simpleName} authentication is computed per request and has no HAR representation; not exported")
        }
        val kept = headers.filter { h ->
            val sensitive = h.key.lowercase() in SENSITIVE_HEADERS && isLiteral(h.value)
            if (sensitive && !o.includeSecrets) { d.warn(r.name, "header '${h.key}' holds a literal secret and was left out"); false } else true
        }
        return Req(http.method.uppercase(), resolve(http.url), kept, query, http.body.let { b -> if (b is Body.Text) b.copy(content = resolve(b.content)) else b })
    }

    private fun urlWithQuery(url: String, q: List<KeyValue>): String =
        if (q.isEmpty()) url else url + (if ('?' in url) "&" else "?") + q.joinToString("&") { "${it.key}=${it.value}" }

    private fun pairs(list: List<KeyValue>) = buildJsonArray { list.forEach { add(buildJsonObject { put("name", it.key); put("value", it.value) }) } }

    private fun entry(r: Request, q: Req, ex: ImportedExample?, o: HarExportOptions, resolve: (String) -> String): JsonElement {
        val full = urlWithQuery(q.url, q.query)
        val qs = full.substringAfter('?', "").split('&').filter { it.isNotEmpty() }.map { seg ->
            fun dec(s: String) = try { URLDecoder.decode(s, Charsets.UTF_8) } catch (_: Exception) { s }
            KeyValue(dec(seg.substringBefore('=')), dec(seg.substringAfter('=', "")))
        }
        val headers = q.headers.toMutableList()
        val post = when (val b = q.body) {
            Body.None -> null
            is Body.Text -> { if (headers.none { it.key.equals("Content-Type", true) }) headers += KeyValue("Content-Type", b.contentType); buildJsonObject { put("mimeType", b.contentType); put("text", b.content) } }
            is Body.Form -> buildJsonObject {
                put("mimeType", "application/x-www-form-urlencoded")
                put("params", pairs(b.fields.filter { it.enabled }.map { KeyValue(resolve(it.key), resolve(it.value)) }))
            }.also { if (headers.none { it.key.equals("Content-Type", true) }) headers += KeyValue("Content-Type", "application/x-www-form-urlencoded") }
            is Body.Multipart -> buildJsonObject {
                put("mimeType", "multipart/form-data")
                put("params", buildJsonArray {
                    b.parts.filter { it.enabled }.forEach { p ->
                        add(buildJsonObject {
                            put("name", p.name)
                            if (p.filePath != null) put("fileName", p.filePath!!) else put("value", resolve(p.value.orEmpty()))
                            p.contentType?.let { put("contentType", it) }
                        })
                    }
                })
            }
            is Body.File -> buildJsonObject { put("mimeType", "application/octet-stream"); put("text", ""); put("comment", "file body ${b.path} not embedded") }
        }
        return buildJsonObject {
            put("startedDateTime", o.started)
            put("time", 0)
            put("comment", r.name)
            put("request", buildJsonObject {
                put("method", q.method); put("url", full); put("httpVersion", "HTTP/1.1")
                put("cookies", buildJsonArray {})
                put("headers", pairs(headers))
                put("queryString", pairs(qs))
                if (post != null) put("postData", post)
                put("headersSize", -1)
                put("bodySize", (q.body as? Body.Text)?.content?.toByteArray()?.size ?: if (post == null) 0 else -1)
            })
            put("response", buildJsonObject {
                val body = ex?.body.orEmpty()
                val ct = ex?.headers?.firstOrNull { it.key.equals("Content-Type", true) }?.value.orEmpty()
                put("status", ex?.status ?: 0); put("statusText", ex?.statusText.orEmpty()); put("httpVersion", "HTTP/1.1")
                put("cookies", buildJsonArray {})
                put("headers", pairs(ex?.headers.orEmpty().map { KeyValue(it.key, it.value) }))
                put("content", buildJsonObject {
                    put("size", body.toByteArray().size); put("mimeType", ct)
                    if (ex != null && ex.body != null) put("text", body)
                })
                put("redirectURL", ""); put("headersSize", -1); put("bodySize", body.toByteArray().size)
            })
            put("cache", buildJsonObject {})
            put("timings", buildJsonObject { put("send", 0); put("wait", 0); put("receive", 0) })
        }
    }
}
