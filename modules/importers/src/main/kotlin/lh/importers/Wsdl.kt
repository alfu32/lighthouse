package lh.importers

import lh.model.Request
import lh.soap.SoapSchemaService
import lh.soap.SoapXml
import lh.soap.WsdlException
import java.nio.file.Files
import java.nio.file.Path

/**
 * WSDL 1.1 → collection of `soap` requests: one folder per SOAP port (flattened when there is only one), one request per
 * operation with the endpoint address, SOAP version, SOAPAction and a sample body drafted from the schema.
 * Imports and includes are followed for local files next to the WSDL only; nothing is fetched from the network.
 */
object WsdlImporter : TextImporter {
    override val id = "wsdl"
    override val displayName = "WSDL 1.1 (SOAP)"

    override fun supportsText(text: String): Boolean {
        val head = text.take(4096)
        return head.contains("http://schemas.xmlsoap.org/wsdl/") && head.contains("definitions")
    }

    override fun importText(text: String, sourceName: String): ImportResult = convert(text, sourceName, null)

    override fun import(path: Path): ImportResult {
        val text = try { Files.readString(path) } catch (e: Exception) {
            return ImportResult(id, diagnostics = listOf(Diagnostic(Severity.ERROR, path.toString(), "cannot read file as UTF-8 text: ${e.message}")))
        }
        return convert(text, path.fileName.toString(), path.toAbsolutePath().parent)
    }

    private fun convert(text: String, sourceName: String, baseDir: Path?): ImportResult {
        val diag = Diagnostics()
        val info = try { SoapSchemaService().inspect(text, baseDir) } catch (e: WsdlException) {
            diag.error(sourceName, e.message ?: "invalid WSDL")
            return ImportResult(id, diagnostics = diag.toList())
        }
        for (p in info.skippedPorts) diag.warn(p, "port skipped: it has no SOAP binding (HTTP GET/POST and MIME bindings are not imported)")
        if (info.operations.isEmpty()) {
            diag.error(sourceName, "the WSDL declares no SOAP operations")
            return ImportResult(id, diagnostics = diag.toList())
        }
        val byPort = info.operations.groupBy { it.service to it.port }
        fun requests(ops: List<lh.soap.SoapOperation>, where: String): List<ImportedItem> = ops.map { op ->
            if (op.address.isBlank()) diag.warn("$where/${op.name}", "the port has no address; set the request URL")
            if (op.sampleBody.contains(">?<") && op.style == "document" && !op.sampleBody.contains("><")) diag.info("$where/${op.name}", "no schema found for the input message; the body is a placeholder")
            ImportedRequest(Request(name = op.name, protocol = "soap", soap = op.toSpec().copy(body = SoapXml.pretty(op.sampleBody)), docs = op.documentation))
        }
        val items: List<ImportedItem> =
            if (byPort.size == 1) requests(info.operations, byPort.keys.single().second)
            else byPort.map { (key, ops) ->
                val v = ops.first().version
                ImportedFolder(name = key.second, description = "Service ${key.first}, SOAP $v, ${ops.first().address}", items = requests(ops, key.second))
            }
        val name = info.name.ifBlank { sourceName.substringBeforeLast('.') }
        return ImportResult(id, ImportedCollection(name, ImportedFolder(name = name, description = info.targetNamespace.ifBlank { null }, items = items)), diagnostics = diag.toList())
    }
}
