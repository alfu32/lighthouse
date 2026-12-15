package lh.soap

import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.parsers.DocumentBuilderFactory

/** XML helpers. Every parser here refuses DOCTYPEs and external entities (XXE, billion laughs). */
object SoapXml {
    const val NS_SOAP11 = "http://schemas.xmlsoap.org/soap/envelope/"
    const val NS_SOAP12 = "http://www.w3.org/2003/05/soap-envelope"

    fun parse(xml: String): Document {
        val f = DocumentBuilderFactory.newInstance()
        f.isNamespaceAware = true
        f.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true)
        f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true)
        f.setFeature("http://xml.org/sax/features/external-general-entities", false)
        f.setFeature("http://xml.org/sax/features/external-parameter-entities", false)
        f.isXIncludeAware = false
        f.isExpandEntityReferences = false
        val b = f.newDocumentBuilder()
        b.setErrorHandler(null)
        return b.parse(InputSource(StringReader(xml)))
    }

    /**
     * Re-indented XML; the input is returned unchanged when it is not well-formed (or carries a DOCTYPE). Written by hand rather
     * than with a JDK Transformer so the output is identical on every JDK: elements with only text stay on one line, mixed
     * content is left exactly as written, comments get their own line.
     */
    fun pretty(xml: String, indent: Int = 2): String = try {
        val doc = parse(xml)
        val sb = StringBuilder()
        Regex("^\\s*(<\\?xml[^>]*\\?>)").find(xml)?.let { sb.append(it.groupValues[1]).append('\n') }
        var n: Node? = doc.firstChild
        while (n != null) { write(n, 0, indent.coerceIn(0, 16), sb); n = n.nextSibling }
        sb.toString().trimEnd()
    } catch (e: Exception) { xml }

    private fun write(n: Node, depth: Int, indent: Int, sb: StringBuilder) {
        val pad = " ".repeat(depth * indent)
        when (n.nodeType) {
            Node.COMMENT_NODE -> sb.append(pad).append("<!--").append(n.nodeValue).append("-->\n")
            Node.PROCESSING_INSTRUCTION_NODE -> sb.append(pad).append("<?").append(n.nodeName).append(' ').append(n.nodeValue).append("?>\n")
            Node.ELEMENT_NODE -> {
                sb.append(pad).append('<').append(n.nodeName)
                val attrs = n.attributes
                for (i in 0 until attrs.length) attrs.item(i).let { sb.append(' ').append(it.nodeName).append("=\"").append(escape(it.nodeValue)).append('"') }
                val kids = (0 until n.childNodes.length).map { n.childNodes.item(it) }
                val isText = { k: Node -> k.nodeType == Node.TEXT_NODE || k.nodeType == Node.CDATA_SECTION_NODE }
                val significant = kids.filterNot { isText(it) && it.nodeValue.isBlank() }
                when {
                    significant.isEmpty() -> sb.append("/>\n")
                    significant.all(isText) -> sb.append('>').append(escapeText(kids.filter(isText).joinToString("") { it.nodeValue })).append("</").append(n.nodeName).append(">\n")
                    significant.any(isText) -> { // mixed content: whitespace matters, keep it verbatim
                        sb.append('>')
                        for (k in kids) if (isText(k)) sb.append(escapeText(k.nodeValue)) else { val inner = StringBuilder(); write(k, 0, 0, inner); sb.append(inner.toString().trimEnd('\n')) }
                        sb.append("</").append(n.nodeName).append(">\n")
                    }
                    else -> { sb.append(">\n"); significant.forEach { write(it, depth + 1, indent, sb) }; sb.append(pad).append("</").append(n.nodeName).append(">\n") }
                }
            }
        }
    }

    private fun escapeText(s: String): String = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")

    fun escape(s: String): String = buildString(s.length + 8) {
        for (c in s) when (c) {
            '&' -> append("&amp;"); '<' -> append("&lt;"); '>' -> append("&gt;"); '"' -> append("&quot;"); '\'' -> append("&apos;")
            else -> append(c)
        }
    }

    fun children(e: Element): List<Element> = (0 until e.childNodes.length).mapNotNull { e.childNodes.item(it) as? Element }
    fun child(e: Element, local: String): Element? = children(e).firstOrNull { (it.localName ?: it.nodeName) == local }

    /** An XML Name is required for element names built from user input (operation and parameter names). */
    fun isName(s: String): Boolean = Regex("[A-Za-z_][A-Za-z0-9_.\\-]*(:[A-Za-z_][A-Za-z0-9_.\\-]*)?").matches(s)
}

/** A SOAP Fault found in a response (1.1 `faultcode`/`faultstring`, 1.2 `Code/Value` + `Reason/Text`). */
data class SoapFault(val code: String, val reason: String, val actor: String? = null, val detail: String? = null) {
    override fun toString(): String = "SOAP Fault $code: $reason"

    companion object {
        /** The fault in [xml], or null when the body is not XML, not a SOAP envelope, or carries no Fault. */
        fun find(xml: String): SoapFault? {
            if (!xml.contains("Fault")) return null
            val root = try { SoapXml.parse(xml).documentElement } catch (e: Exception) { return null }
            if (root.localName != "Envelope") return null
            val body = SoapXml.child(root, "Body") ?: return null
            val fault = SoapXml.child(body, "Fault") ?: return null
            return if (root.namespaceURI == SoapXml.NS_SOAP12) {
                val code = SoapXml.child(fault, "Code")
                val value = code?.let { SoapXml.child(it, "Value") }?.textContent?.trim().orEmpty()
                val sub = code?.let { SoapXml.child(it, "Subcode") }?.let { SoapXml.child(it, "Value") }?.textContent?.trim()
                val reason = SoapXml.child(fault, "Reason")?.let { SoapXml.child(it, "Text") }?.textContent?.trim().orEmpty()
                SoapFault(listOfNotNull(value, sub).joinToString("/"), reason, SoapXml.child(fault, "Role")?.textContent?.trim(), SoapXml.child(fault, "Detail")?.textContent?.trim()?.ifEmpty { null })
            } else {
                SoapFault(
                    SoapXml.child(fault, "faultcode")?.textContent?.trim().orEmpty(), SoapXml.child(fault, "faultstring")?.textContent?.trim().orEmpty(),
                    SoapXml.child(fault, "faultactor")?.textContent?.trim(), SoapXml.child(fault, "detail")?.textContent?.trim()?.ifEmpty { null },
                )
            }
        }
    }
}
