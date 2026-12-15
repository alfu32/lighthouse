package lh.app.proto.soap

import lh.model.SoapSpec
import lh.soap.SoapEnvelopeBuilder
import lh.soap.SoapFault
import lh.soap.SoapOperation
import lh.soap.SoapSchemaService
import lh.soap.SoapXml
import lh.soap.WsdlException
import java.nio.file.Files
import java.nio.file.Path

/** Logic of the SOAP editor that needs no widgets: which input is in effect, the envelope preview, WSDL loading. */
object SoapEditorModel {
    enum class Source(val label: String) {
        ENVELOPE("Sending the full envelope (the Body and Operation tabs are ignored)"),
        BODY("Sending the Body tab wrapped in an envelope"),
        OPERATION("Sending the operation and its parameters"),
        NOTHING("Nothing to send yet: fill in the Body, the Operation or the Envelope tab"),
    }

    /** Same precedence as the engine: envelope, then body, then operation. */
    fun source(s: SoapSpec): Source = when {
        s.envelope.isNotBlank() -> Source.ENVELOPE
        s.body.isNotBlank() -> Source.BODY
        s.operation.isNotBlank() -> Source.OPERATION
        else -> Source.NOTHING
    }

    /** The envelope a send would produce (pretty-printed), or the reason it cannot be built. Timestamps and nonces differ per send. */
    fun preview(s: SoapSpec): Result<String> = try {
        Result.success(SoapXml.pretty(SoapEnvelopeBuilder().build(s)))
    } catch (e: IllegalArgumentException) { Result.failure(e) }

    /** One-line problem for the notice line, or null. */
    fun problem(s: SoapSpec): String? {
        if (source(s) == Source.NOTHING) return null
        preview(s).exceptionOrNull()?.let { return it.message }
        val xml = when (source(s)) { Source.ENVELOPE -> s.envelope; Source.BODY -> "<x>${s.body}</x>"; else -> return null }
        if ("{{" in xml) return null // variables may stand for markup; it is checked when sent
        return try { SoapXml.parse(xml); null } catch (e: Exception) { "XML is not well-formed: ${e.message?.take(120)}" }
    }

    fun format(xml: String): String = SoapXml.pretty(xml)

    /** `soap:Header` fragments are edited as one text, separated by blank lines. */
    fun headersText(s: SoapSpec): String = s.soapHeaders.joinToString("\n\n")
    fun headersOf(text: String): List<String> = text.split(Regex("\\n\\s*\\n")).map { it.trim() }.filter { it.isNotEmpty() }

    class Wsdl(val operations: List<SoapOperation>, val error: String?)

    /** Reads a WSDL file (relative paths against [root]). Never throws; local imports only. */
    fun loadWsdl(path: String, root: Path?): Wsdl {
        val p = path.trim()
        if (p.isEmpty()) return Wsdl(emptyList(), "Enter the path of a .wsdl file")
        if (p.contains("://")) return Wsdl(emptyList(), "Download the WSDL first: only local files are read")
        val file = runCatching { (root?.resolve(p) ?: Path.of(p)).normalize() }.getOrNull() ?: return Wsdl(emptyList(), "Invalid path")
        if (!Files.isRegularFile(file)) return Wsdl(emptyList(), "File not found: $file")
        return try {
            val ops = SoapSchemaService().loadFile(file)
            Wsdl(ops, if (ops.isEmpty()) "The WSDL declares no SOAP operations" else null)
        } catch (e: WsdlException) { Wsdl(emptyList(), e.message) } catch (e: Exception) { Wsdl(emptyList(), "Cannot read the file: ${e.message}") }
    }

    fun label(op: SoapOperation): String = "${op.port} / ${op.name}  (SOAP ${op.version}, ${op.style})"

    /** Points the request at [op]: endpoint, version, action and the sample body; envelope and operation form are cleared so the body is in effect. */
    fun apply(s: SoapSpec, op: SoapOperation): SoapSpec =
        s.copy(url = op.address.ifBlank { s.url }, version = op.version, action = op.action, body = SoapXml.pretty(op.sampleBody), envelope = "", operation = "", namespace = "", parameters = emptyList())

    /** What the response view shows above the XML: the fault, or nothing. */
    fun faultLine(body: String): String? = SoapFault.find(body)?.toString()
}
