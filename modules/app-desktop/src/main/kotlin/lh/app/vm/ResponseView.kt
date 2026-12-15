package lh.app.vm

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import lh.exec.HttpResponse
import lh.exec.Timings
import java.io.StringReader
import java.io.StringWriter
import java.nio.charset.Charset
import javax.xml.XMLConstants
import javax.xml.transform.OutputKeys
import javax.xml.transform.TransformerFactory
import javax.xml.transform.stream.StreamResult
import javax.xml.transform.stream.StreamSource

data class CookieRow(val name: String, val value: String, val attributes: String)

/** Display model of a response (FR-HTTP-08). Pure data: no Swing. */
data class ResponseView(
    val status: Int,
    val statusText: String,
    val headers: List<Pair<String, String>>,
    val contentType: String?,
    /** Editor language id: json, xml, html, javascript, yaml, graphql or plain. */
    val language: String,
    val raw: String,
    /** Pretty-printed body when the format is known and valid, otherwise the same as [raw]. */
    val pretty: String,
    val truncated: Boolean,
    val sizeBytes: Long,
    val binary: Boolean,
    val bodyFile: String?,
    val timings: Timings,
    val redirects: List<String>,
    val cookies: List<CookieRow>,
    val logs: List<String>,
    /** gRPC trailers (also part of [headers], which stays the merged view); empty for other protocols. */
    val trailers: List<Pair<String, String>> = emptyList(),
) {
    /** [headers] without the trailers. */
    val headersOnly: List<Pair<String, String>> get() = if (trailers.isEmpty()) headers else headers.dropLast(trailers.size)
    val sizeLabel: String get() = ResponseViews.formatSize(sizeBytes)
    val durationLabel: String get() = ResponseViews.formatDuration(timings.totalMs)
}

object ResponseViews {
    /** Bodies above this many characters are shown truncated (FR-HTTP-09). The read-only large-text viewer copes with tens of MB. */
    const val MAX_DISPLAY_CHARS = 64_000_000

    /** Above this size pretty-printing switches from the strict parser to the editor's linear-time formatter (no giant object tree). */
    const val STRICT_PRETTY_MAX_CHARS = 1_000_000

    private val prettyJson = Json { prettyPrint = true; prettyPrintIndent = "  " }
    private val plainJson = Json

    fun from(response: HttpResponse, logs: List<String> = emptyList()): ResponseView {
        val contentType = response.headers.firstOrNull { it.first.equals("Content-Type", true) }?.second
        val bytes = response.body
        val binary = looksBinary(contentType, bytes)
        val language = languageOf(contentType, bytes)
        val text: String
        var truncated = response.bodyFile != null
        if (binary) {
            text = hexDump(bytes, 512) + if (bytes.size > 512 || response.bodyFile != null) "\n… binary body, ${formatSize(response.sizeBytes)} total" else ""
        } else {
            val decoded = String(bytes, charsetOf(contentType))
            if (decoded.length > MAX_DISPLAY_CHARS) { text = decoded.substring(0, MAX_DISPLAY_CHARS); truncated = true } else text = decoded
        }
        val pretty = if (binary || truncated) text else prettyPrint(text, language) ?: text
        return ResponseView(
            status = response.status, statusText = response.statusText, headers = response.headers, contentType = contentType,
            language = if (binary) "plain" else language, raw = text, pretty = pretty, truncated = truncated, sizeBytes = response.sizeBytes,
            binary = binary, bodyFile = response.bodyFile, timings = response.timings, redirects = response.redirects,
            cookies = parseSetCookies(response.headers), logs = logs, trailers = response.trailers,
        )
    }

    fun languageOf(contentType: String?, body: ByteArray = ByteArray(0)): String {
        val ct = contentType?.lowercase().orEmpty()
        return when {
            "json" in ct -> "json"
            "xml" in ct -> "xml"
            "html" in ct -> "html"
            "javascript" in ct || "ecmascript" in ct -> "javascript"
            "yaml" in ct -> "yaml"
            "graphql" in ct -> "graphql"
            else -> {
                val head = String(body, 0, minOf(body.size, 64), Charsets.UTF_8).trimStart()
                when {
                    head.startsWith("{") || head.startsWith("[") -> "json"
                    head.startsWith("<?xml") -> "xml"
                    head.startsWith("<!doctype html", true) || head.startsWith("<html", true) -> "html"
                    else -> "plain"
                }
            }
        }
    }

    fun charsetOf(contentType: String?): Charset {
        val cs = contentType?.let { Regex("charset=\"?([A-Za-z0-9_.:-]+)", RegexOption.IGNORE_CASE).find(it)?.groupValues?.get(1) }
        return runCatching { if (cs != null) Charset.forName(cs) else Charsets.UTF_8 }.getOrDefault(Charsets.UTF_8)
    }

    fun looksBinary(contentType: String?, bytes: ByteArray): Boolean {
        val ct = contentType?.lowercase().orEmpty()
        if (ct.startsWith("image/") || ct.startsWith("audio/") || ct.startsWith("video/") || ct.contains("octet-stream") ||
            ct.contains("pdf") || ct.contains("zip") || ct.contains("protobuf")) return true
        val n = minOf(bytes.size, 1024)
        if (n == 0) return false
        var bad = 0
        for (i in 0 until n) { val b = bytes[i].toInt() and 0xff; if (b == 0 || (b < 9) || (b in 14..31)) bad++ }
        return bad * 20 > n
    }

    fun prettyPrint(text: String, language: String): String? = when {
        text.length > STRICT_PRETTY_MAX_CHARS -> when (language) {
            "json" -> lh.editor.Formatters.prettyJson(text)
            "xml", "html" -> lh.editor.Formatters.prettyXml(text)
            else -> null
        }
        language == "json" -> prettyJson(text)
        language == "xml" -> prettyXml(text)
        else -> null
    }

    fun prettyJson(text: String): String? = try {
        val el = plainJson.parseToJsonElement(text)
        prettyJson.encodeToString(JsonElement.serializer(), el)
    } catch (_: Exception) { null }

    fun prettyXml(text: String): String? = try {
        val tf = TransformerFactory.newInstance().apply {
            setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
            runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "") }
            runCatching { setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "") }
        }
        val t = tf.newTransformer().apply {
            setOutputProperty(OutputKeys.INDENT, "yes")
            setOutputProperty("{http://xml.apache.org/xslt}indent-amount", "2")
            setOutputProperty(OutputKeys.OMIT_XML_DECLARATION, if (text.trimStart().startsWith("<?xml")) "no" else "yes")
        }
        val out = StringWriter()
        t.transform(StreamSource(StringReader(text)), StreamResult(out))
        out.toString().trim()
    } catch (_: Exception) { null }

    fun parseSetCookies(headers: List<Pair<String, String>>): List<CookieRow> =
        headers.filter { it.first.equals("Set-Cookie", true) }.map { (_, v) ->
            val parts = v.split(';')
            val nv = parts.first().trim()
            CookieRow(nv.substringBefore('=').trim(), nv.substringAfter('=', "").trim(), parts.drop(1).joinToString("; ") { it.trim() })
        }

    fun hexDump(bytes: ByteArray, max: Int): String {
        val n = minOf(bytes.size, max)
        val sb = StringBuilder()
        var i = 0
        while (i < n) {
            val end = minOf(i + 16, n)
            sb.append("%08x  ".format(i))
            for (j in i until i + 16) sb.append(if (j < end) "%02x ".format(bytes[j]) else "   ")
            sb.append(' ')
            for (j in i until end) { val c = bytes[j].toInt() and 0xff; sb.append(if (c in 32..126) c.toChar() else '.') }
            sb.append('\n')
            i += 16
        }
        return sb.toString().trimEnd()
    }

    fun formatSize(bytes: Long): String = when {
        bytes < 1024 -> "$bytes B"
        bytes < 1024 * 1024 -> "%.1f KB".format(bytes / 1024.0)
        bytes < 1024L * 1024 * 1024 -> "%.1f MB".format(bytes / (1024.0 * 1024))
        else -> "%.2f GB".format(bytes / (1024.0 * 1024 * 1024))
    }

    fun formatDuration(ms: Long): String = if (ms < 1000) "$ms ms" else "%.2f s".format(ms / 1000.0)

    /** 2xx success, 3xx redirect, 4xx client error, 5xx server error, else other. */
    fun statusClass(code: Int): String = when (code) {
        in 200..299 -> "success"; in 300..399 -> "redirect"; in 400..499 -> "client-error"; in 500..599 -> "server-error"; else -> "other"
    }
}
