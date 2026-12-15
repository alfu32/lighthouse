package lh.soap

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import lh.exec.Capability
import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.exec.ResolvedRequest
import lh.http.HttpEngine
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.SoapAttachment
import lh.model.SoapSpec
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.UUID

class SoapEngineConfig(
    /** Shared HTTP engine (the runner's, so cookies and connection pools are shared); null = a private one. */
    val http: HttpEngine? = null,
    val envelopes: SoapEnvelopeBuilder = SoapEnvelopeBuilder(),
)

/**
 * `soap` protocol engine (FR-SOAP): builds the envelope and sends ONE HTTP POST through [HttpEngine], so TLS policy, proxy,
 * redirects, cookies, timings and large-body handling are exactly those of plain HTTP.
 *
 * Events are the HTTP engine's (Started, Sent, Response, Completed/Failed) plus:
 *  - `Log("debug", "SOAP 1.x <action>")` before sending;
 *  - when the response carries a SOAP Fault: `Log("warn", "SOAP Fault <code>: <reason>")`, and with `failOnFault` (default)
 *    the run ends with `Failed("SOAP Fault <code>: <reason>")` AFTER the `Response` event, so the fault envelope is still
 *    available to reports, scripts and assertions. Set `failOnFault: false` to assert on faults yourself.
 *
 * Headers: SOAP 1.1 sends `Content-Type: text/xml; charset=utf-8` and `SOAPAction: "<action>"`; SOAP 1.2 sends
 * `Content-Type: application/soap+xml; charset=utf-8; action="<action>"`. A user header of the same name wins.
 * Attachments switch to MTOM (`multipart/related; type="application/xop+xml"`).
 */
class SoapEngine(val config: SoapEngineConfig = SoapEngineConfig()) : ProtocolEngine, AutoCloseable {
    override val id: String = "soap"
    override val capabilities: Set<Capability> = setOf(Capability.SCRIPT_HOOKS, Capability.MOCKABLE)

    private val ownsHttp = config.http == null
    private val http: HttpEngine by lazy { config.http ?: HttpEngine() }
    override fun close() { if (ownsHttp) http.close() }

    override fun execute(request: ResolvedRequest): Flow<ExecEvent> = flow {
        val spec = request.request.soap
        if (spec == null) { emit(ExecEvent.Started(request.request.name)); emit(ExecEvent.Failed("request has no soap section")); return@flow }
        if (spec.url.isBlank()) { emit(ExecEvent.Started(request.request.name)); emit(ExecEvent.Failed("SOAP request has no url")); return@flow }
        var tmp: Path? = null
        try {
            val prepared = try { prepare(spec) } catch (e: IllegalArgumentException) {
                emit(ExecEvent.Started(request.request.name)); emit(ExecEvent.Failed(e.message ?: "invalid SOAP request", e)); return@flow
            }
            tmp = prepared.tempFile
            val httpReq = request.request.copy(protocol = "http", http = prepared.http)
            var fault: SoapFault? = null
            http.execute(request.copy(request = httpReq)).collect { e ->
                when (e) {
                    is ExecEvent.Started -> { emit(e); emit(ExecEvent.Log("debug", "SOAP ${if (SoapEnvelopeBuilder.is12(spec.version)) "1.2" else "1.1"} ${spec.action}".trim())) }
                    is ExecEvent.Response -> {
                        emit(e)
                        fault = SoapFault.find(xmlPart(e.response.body, e.response.headers))
                        fault?.let { emit(ExecEvent.Log("warn", it.toString())) }
                    }
                    is ExecEvent.Completed -> { val f = fault; if (f != null && spec.failOnFault) emit(ExecEvent.Failed(f.toString())) else emit(e) }
                    else -> emit(e)
                }
            }
        } finally {
            tmp?.let { runCatching { Files.deleteIfExists(it) } }
        }
    }

    class Prepared(val http: HttpSpec, val envelope: String, val tempFile: Path?)

    /** The HTTP request for [spec] (public so the GUI can preview the wire form). */
    fun prepare(spec: SoapSpec): Prepared {
        val v12 = SoapEnvelopeBuilder.is12(spec.version)
        var envelope = config.envelopes.build(spec)
        val userHeaders = spec.headers.filter { it.enabled && it.key.isNotBlank() }
        fun has(name: String) = userHeaders.any { it.key.equals(name, true) }
        val headers = userHeaders.toMutableList()
        val action = spec.action.trim().removeSurrounding("\"")
        val baseType = if (v12) "application/soap+xml" else "text/xml"

        val atts = spec.attachments
        if (atts.isEmpty()) {
            if (!has("Content-Type")) headers += KeyValue("Content-Type", if (v12 && action.isNotEmpty()) "$baseType; charset=utf-8; action=\"$action\"" else "$baseType; charset=utf-8")
            if (!v12 && !has("SOAPAction")) headers += KeyValue("SOAPAction", "\"$action\"")
            return Prepared(HttpSpec(method = "POST", url = spec.url, headers = headers, body = Body.Text(baseType, envelope), options = spec.options), envelope, null)
        }

        // MTOM: root part application/xop+xml, then one binary part per attachment.
        for (a in atts) {
            require(a.contentId.isNotBlank()) { "attachment needs a contentId" }
            val include = "<xop:Include xmlns:xop=\"http://www.w3.org/2004/08/xop/include\" href=\"cid:${SoapXml.escape(a.contentId)}\"/>"
            envelope = envelope.replace(">cid:${a.contentId}<", ">$include<")
        }
        val boundary = "MIME_boundary_" + UUID.randomUUID().toString().replace("-", "")
        val rootId = "root.message@lighthouse"
        val file = Files.createTempFile("lh-soap-", ".mime")
        try {
            Files.newOutputStream(file).use { out ->
                fun line(s: String = "") = out.write((s + "\r\n").toByteArray(Charsets.UTF_8))
                line("--$boundary")
                line("Content-Type: application/xop+xml; charset=UTF-8; type=\"$baseType\"")
                line("Content-Transfer-Encoding: 8bit")
                line("Content-ID: <$rootId>")
                line()
                out.write(envelope.toByteArray(Charsets.UTF_8)); line()
                for (a in atts) {
                    line("--$boundary")
                    line("Content-Type: ${a.contentType}")
                    line("Content-Transfer-Encoding: binary")
                    line("Content-ID: <${a.contentId}>")
                    line()
                    out.write(bytes(a)); line()
                }
                line("--$boundary--")
            }
        } catch (e: Exception) { runCatching { Files.deleteIfExists(file) }; throw if (e is IllegalArgumentException) e else IllegalArgumentException("attachment: ${e.message ?: e.javaClass.simpleName}", e) }
        if (!has("Content-Type")) {
            val startInfo = if (v12 && action.isNotEmpty()) "$baseType; action=\\\"$action\\\"" else baseType
            headers += KeyValue("Content-Type", "multipart/related; type=\"application/xop+xml\"; start=\"<$rootId>\"; start-info=\"$startInfo\"; boundary=\"$boundary\"")
        }
        if (!v12 && !has("SOAPAction")) headers += KeyValue("SOAPAction", "\"$action\"")
        if (!has("MIME-Version")) headers += KeyValue("MIME-Version", "1.0")
        return Prepared(HttpSpec(method = "POST", url = spec.url, headers = headers, body = Body.File(file.toString()), options = spec.options), envelope, file)
    }

    private fun bytes(a: SoapAttachment): ByteArray = when {
        a.base64 != null -> try { Base64.getMimeDecoder().decode(a.base64) } catch (e: IllegalArgumentException) { throw IllegalArgumentException("attachment '${a.contentId}': invalid base64") }
        a.filePath != null -> Path.of(a.filePath!!).let { p -> if (!Files.isRegularFile(p)) throw IllegalArgumentException("attachment '${a.contentId}': file not found: ${a.filePath}") else Files.readAllBytes(p) }
        else -> throw IllegalArgumentException("attachment '${a.contentId}' needs filePath or base64")
    }

    companion object {
        /** The XML of a response: the body itself, or the root part of a multipart/related (MTOM) response. */
        fun xmlPart(body: ByteArray, headers: List<Pair<String, String>>): String {
            val text = String(body, Charsets.UTF_8)
            val ct = headers.firstOrNull { it.first.equals("Content-Type", true) }?.second.orEmpty()
            if (!ct.startsWith("multipart/", true)) return text
            val boundary = Regex("boundary=\"?([^\";]+)\"?", RegexOption.IGNORE_CASE).find(ct)?.groupValues?.get(1) ?: return text
            val first = text.split("--$boundary").getOrNull(1) ?: return text
            val sep = first.indexOf("\r\n\r\n").takeIf { it >= 0 }?.let { it + 4 } ?: first.indexOf("\n\n").takeIf { it >= 0 }?.let { it + 2 } ?: return text
            return first.substring(sep).trim()
        }
    }
}
