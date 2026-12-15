package lh.soap

import lh.model.SoapSpec
import org.w3c.dom.Element
import java.nio.file.Files
import java.nio.file.Path

/** One callable operation of a WSDL 1.1 port. */
data class SoapOperation(
    val service: String,
    val port: String,
    val name: String,
    /** "1.1" or "1.2" (from the binding's SOAP namespace). */
    val version: String,
    val address: String,
    val action: String,
    /** "document" or "rpc". */
    val style: String,
    val documentation: String? = null,
    /** Sample `soap:Body` content for the input message (placeholders `?`, `0`, `false`, …). */
    val sampleBody: String,
) {
    fun toSpec(): SoapSpec = SoapSpec(url = address, version = version, action = action, body = sampleBody)
    fun sampleEnvelope(): String = SoapEnvelopeBuilder().build(toSpec())
}

class WsdlException(message: String) : Exception(message)

/** WSDL 1.1 reader with the XSD basics needed to draft request bodies (sequence/all/choice, simple types, element refs, imports of local files). */
class SoapSchemaService {
    companion object {
        const val NS_WSDL = "http://schemas.xmlsoap.org/wsdl/"
        const val NS_WSDL_SOAP11 = "http://schemas.xmlsoap.org/wsdl/soap/"
        const val NS_WSDL_SOAP12 = "http://schemas.xmlsoap.org/wsdl/soap12/"
        const val NS_XSD = "http://www.w3.org/2001/XMLSchema"
        private const val MAX_DEPTH = 8
    }

    fun loadFile(path: Path): List<SoapOperation> = load(Files.readString(path), path.toAbsolutePath().parent)

    /**
     * Operations of every SOAP port in [wsdl]. [baseDir] lets `wsdl:import` / `xsd:import|include` with relative
     * `location`s load local files; remote locations are never fetched.
     */
    fun load(wsdl: String, baseDir: Path? = null): List<SoapOperation> = inspect(wsdl, baseDir).operations

    /** [load] plus what a caller needs to report: the document name and the ports that are not SOAP (HTTP GET/POST, MIME bindings). */
    class WsdlInfo(val name: String, val targetNamespace: String, val operations: List<SoapOperation>, val skippedPorts: List<String>)

    fun inspect(wsdl: String, baseDir: Path? = null): WsdlInfo {
        val root = try { SoapXml.parse(wsdl).documentElement } catch (e: Exception) { throw WsdlException("not well-formed XML: ${e.message?.take(120)}") }
        if (root.localName != "definitions" || root.namespaceURI != NS_WSDL) throw WsdlException("not a WSDL 1.1 document (root element is <${root.nodeName}>)")
        val docs = mutableListOf(root)
        collectWsdlImports(root, baseDir, docs, HashSet())
        val model = Model()
        for (d in docs) {
            val tns = d.getAttribute("targetNamespace")
            for (c in SoapXml.children(d)) when (c.localName) {
                "types" -> SoapXml.children(c).filter { it.localName == "schema" && it.namespaceURI == NS_XSD }.forEach { loadSchema(it, baseDir, model, HashSet()) }
                "message" -> model.messages[QN(tns, c.getAttribute("name"))] = SoapXml.children(c).filter { it.localName == "part" }
                "portType" -> model.portTypes[QN(tns, c.getAttribute("name"))] = c
                "binding" -> model.bindings[QN(tns, c.getAttribute("name"))] = c
                "service" -> model.services += c
            }
        }
        val out = mutableListOf<SoapOperation>()
        val skipped = mutableListOf<String>()
        for (svc in model.services) for (port in SoapXml.children(svc).filter { it.localName == "port" }) {
            val addr = SoapXml.children(port).firstOrNull { it.localName == "address" && (it.namespaceURI == NS_WSDL_SOAP11 || it.namespaceURI == NS_WSDL_SOAP12) }
            if (addr == null) { skipped += port.getAttribute("name"); continue }
            val version = if (addr.namespaceURI == NS_WSDL_SOAP12) "1.2" else "1.1"
            val binding = model.bindings[qname(port, port.getAttribute("binding"))]
            if (binding == null) { skipped += port.getAttribute("name"); continue }
            val soapBinding = SoapXml.children(binding).firstOrNull { it.localName == "binding" && it.namespaceURI == addr.namespaceURI }
            val defaultStyle = soapBinding?.getAttribute("style")?.ifBlank { null } ?: "document"
            val portType = model.portTypes[qname(binding, binding.getAttribute("type"))]
            for (bop in SoapXml.children(binding).filter { it.localName == "operation" && it.namespaceURI == NS_WSDL }) {
                val name = bop.getAttribute("name")
                val soapOp = SoapXml.children(bop).firstOrNull { it.localName == "operation" && it.namespaceURI == addr.namespaceURI }
                val style = soapOp?.getAttribute("style")?.ifBlank { null } ?: defaultStyle
                val ptOp = portType?.let { pt -> SoapXml.children(pt).firstOrNull { it.localName == "operation" && it.getAttribute("name") == name } }
                val inputMsg = ptOp?.let { SoapXml.child(it, "input") }?.let { model.messages[qname(it, it.getAttribute("message"))] }.orEmpty()
                val bodyNs = SoapXml.child(bop, "input")?.let { SoapXml.child(it, "body") }?.getAttribute("namespace")?.ifBlank { null }
                out += SoapOperation(
                    service = svc.getAttribute("name"), port = port.getAttribute("name"), name = name, version = version,
                    address = addr.getAttribute("location"), action = soapOp?.getAttribute("soapAction").orEmpty(), style = style,
                    documentation = ptOp?.let { SoapXml.child(it, "documentation") }?.textContent?.trim()?.ifEmpty { null },
                    sampleBody = sampleBody(model, style, name, bodyNs ?: (portType?.ownerDocument?.documentElement?.getAttribute("targetNamespace").orEmpty()), inputMsg),
                )
            }
        }
        val name = root.getAttribute("name").ifBlank { model.services.firstOrNull()?.getAttribute("name").orEmpty() }
        return WsdlInfo(name, root.getAttribute("targetNamespace"), out, skipped)
    }

    // ---- model -------------------------------------------------------------------------------------------------

    private data class QN(val ns: String, val local: String)
    private class Model {
        val messages = HashMap<QN, List<Element>>()
        val portTypes = HashMap<QN, Element>()
        val bindings = HashMap<QN, Element>()
        val services = ArrayList<Element>()
        val elements = HashMap<QN, Element>()
        val types = HashMap<QN, Element>()
        /** Schemas with elementFormDefault="qualified" (local elements carry the namespace). */
        val qualified = HashSet<String>()
    }

    private fun qname(ctx: Element, value: String): QN {
        val prefix = value.substringBefore(':', "")
        val local = value.substringAfter(':')
        val ns = (if (prefix.isEmpty()) ctx.lookupNamespaceURI(null) else ctx.lookupNamespaceURI(prefix)).orEmpty()
        return QN(ns, local)
    }

    private fun readLocal(baseDir: Path?, location: String): Element? {
        if (baseDir == null || location.isBlank() || location.contains("://")) return null
        val p = baseDir.resolve(location).normalize()
        if (!Files.isRegularFile(p)) return null
        return runCatching { SoapXml.parse(Files.readString(p)).documentElement }.getOrNull()
    }

    private fun collectWsdlImports(root: Element, baseDir: Path?, into: MutableList<Element>, seen: MutableSet<String>) {
        for (imp in SoapXml.children(root).filter { it.localName == "import" && it.namespaceURI == NS_WSDL }) {
            val loc = imp.getAttribute("location")
            if (!seen.add(loc)) continue
            val d = readLocal(baseDir, loc) ?: continue
            if (d.localName == "definitions") { into += d; collectWsdlImports(d, baseDir, into, seen) }
        }
    }

    private fun loadSchema(schema: Element, baseDir: Path?, model: Model, seen: MutableSet<String>) {
        val tns = schema.getAttribute("targetNamespace")
        if (schema.getAttribute("elementFormDefault") == "qualified") model.qualified += tns
        for (c in SoapXml.children(schema)) when (c.localName) {
            "element" -> model.elements[QN(tns, c.getAttribute("name"))] = c
            "complexType", "simpleType" -> model.types[QN(tns, c.getAttribute("name"))] = c
            "import", "include" -> {
                val loc = c.getAttribute("schemaLocation")
                if (loc.isNotBlank() && seen.add(loc)) readLocal(baseDir, loc)?.takeIf { it.localName == "schema" }?.let { loadSchema(it, baseDir, model, seen) }
            }
        }
    }

    // ---- sample generation ---------------------------------------------------------------------------------------

    /*
     * Samples use ONE prefix, `m`, for whatever namespace the current subtree is in: it is declared where the namespace changes
     * and inherited below, so a qualified schema does not repeat the declaration on every element. [bound] is the namespace `m`
     * currently stands for.
     */
    private fun open(local: String, ns: String, bound: String?): Pair<String, String> = when {
        ns.isEmpty() -> local to local
        ns == bound -> "m:$local" to "m:$local"
        else -> "m:$local xmlns:m=\"${SoapXml.escape(ns)}\"" to "m:$local"
    }

    private fun sampleBody(model: Model, style: String, operation: String, opNs: String, parts: List<Element>): String {
        if (style == "rpc") {
            val (o, c) = open(operation, opNs, null)
            return buildString {
                append('<').append(o).append('>')
                for (p in parts) {
                    // RPC part accessors are unqualified (WS-I BP R2735).
                    val name = p.getAttribute("name")
                    append('<').append(name).append('>')
                    val type = p.getAttribute("type")
                    if (type.isNotBlank()) append(typeContent(model, qname(p, type), HashSet(), 0, null, opNs.ifEmpty { null }))
                    else if (p.getAttribute("element").isNotBlank()) append(elementByRef(model, qname(p, p.getAttribute("element")), HashSet(), 0, opNs.ifEmpty { null }))
                    append("</").append(name).append('>')
                }
                append("</").append(c).append('>')
            }
        }
        // document/literal: each part names a global element.
        return parts.joinToString("") { p ->
            val ref = p.getAttribute("element")
            if (ref.isNotBlank()) elementByRef(model, qname(p, ref), HashSet(), 0, null)
            else "<${p.getAttribute("name")}>${typeContent(model, qname(p, p.getAttribute("type")), HashSet(), 0, null, null)}</${p.getAttribute("name")}>"
        }.ifEmpty { open(operation, opNs, null).let { (o, _) -> "<$o/>" } }
    }

    private fun elementByRef(model: Model, q: QN, stack: MutableSet<QN>, depth: Int, bound: String?): String {
        val (o, c) = open(q.local, q.ns, bound)
        val inner = model.elements[q]?.let { elementContent(model, it, q.ns, stack, depth, q.ns.ifEmpty { bound }) } ?: "?"
        return "<$o>$inner</$c>"
    }

    /** Content of an element declaration: its named type, or its anonymous complex/simple type. */
    private fun elementContent(model: Model, decl: Element, schemaNs: String, stack: MutableSet<QN>, depth: Int, bound: String?): String {
        val type = decl.getAttribute("type")
        if (type.isNotBlank()) return typeContent(model, qname(decl, type), stack, depth, schemaNs, bound)
        SoapXml.child(decl, "complexType")?.let { return complexContent(model, it, schemaNs, stack, depth, bound) }
        SoapXml.child(decl, "simpleType")?.let { return simpleSample(model, it) }
        return "?"
    }

    private fun typeContent(model: Model, q: QN, stack: MutableSet<QN>, depth: Int, schemaNs: String?, bound: String?): String {
        if (q.ns == NS_XSD) return builtin(q.local)
        val t = model.types[q] ?: return "?"
        if (t.localName == "simpleType") return simpleSample(model, t)
        if (depth >= MAX_DEPTH || !stack.add(q)) return "" // recursive type: stop
        return try { complexContent(model, t, q.ns.ifEmpty { schemaNs.orEmpty() }, stack, depth, bound) } finally { stack.remove(q) }
    }

    private fun complexContent(model: Model, ct: Element, schemaNs: String, stack: MutableSet<QN>, depth: Int, bound: String?): String {
        val sb = StringBuilder()
        fun particles(group: Element) {
            for (c in SoapXml.children(group)) when (c.localName) {
                "element" -> {
                    val ref = c.getAttribute("ref")
                    if (ref.isNotBlank()) { sb.append(elementByRef(model, qname(c, ref), stack, depth + 1, bound)); continue }
                    val name = c.getAttribute("name")
                    val qualified = c.getAttribute("form") == "qualified" || (c.getAttribute("form").isBlank() && schemaNs in model.qualified)
                    val (o, cl) = open(name, if (qualified) schemaNs else "", bound)
                    val inner = if (qualified && schemaNs.isNotEmpty()) schemaNs else bound
                    if (c.getAttribute("minOccurs") == "0") sb.append("<!--Optional:-->")
                    if (c.getAttribute("maxOccurs").let { it == "unbounded" || (it.toIntOrNull() ?: 1) > 1 }) sb.append("<!--Zero or more repetitions:-->")
                    sb.append('<').append(o).append('>').append(elementContent(model, c, schemaNs, stack, depth + 1, inner)).append("</").append(cl).append('>')
                }
                "sequence", "all" -> particles(c)
                "choice" -> { sb.append("<!--You have a CHOICE of the next ${SoapXml.children(c).size} items at this level-->"); particles(c) }
            }
        }
        for (c in SoapXml.children(ct)) when (c.localName) {
            "sequence", "all", "choice" -> { particles(ct); break }
            "complexContent", "simpleContent" -> SoapXml.children(c).firstOrNull { it.localName == "extension" || it.localName == "restriction" }?.let { ext ->
                val base = ext.getAttribute("base")
                if (base.isNotBlank()) sb.append(typeContent(model, qname(ext, base), stack, depth + 1, schemaNs, bound))
                particles(ext)
            }
        }
        return sb.toString()
    }

    private fun simpleSample(model: Model, st: Element): String {
        val restriction = SoapXml.child(st, "restriction") ?: return "?"
        SoapXml.children(restriction).firstOrNull { it.localName == "enumeration" }?.let { return SoapXml.escape(it.getAttribute("value")) }
        val base = restriction.getAttribute("base")
        if (base.isBlank()) return "?"
        val q = qname(restriction, base)
        return if (q.ns == NS_XSD) builtin(q.local) else model.types[q]?.takeIf { it.localName == "simpleType" }?.let { simpleSample(model, it) } ?: "?"
    }

    private fun builtin(xsd: String): String = when (xsd) {
        "int", "integer", "long", "short", "byte", "unsignedInt", "unsignedLong", "unsignedShort", "unsignedByte",
        "nonNegativeInteger", "positiveInteger", "nonPositiveInteger", "negativeInteger" -> "0"
        "decimal", "float", "double" -> "0.0"
        "boolean" -> "false"
        "date" -> "2000-01-01"
        "dateTime" -> "2000-01-01T00:00:00Z"
        "time" -> "00:00:00"
        "base64Binary" -> "cGxhY2Vob2xkZXI="
        "hexBinary" -> "00"
        "anyURI" -> "http://example.com/"
        else -> "?"
    }
}
