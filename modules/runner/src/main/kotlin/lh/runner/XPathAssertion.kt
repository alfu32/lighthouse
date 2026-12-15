package lh.runner

import lh.model.Assertion
import lh.script.api.AssertionEngine
import lh.script.api.AssertionTarget
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.w3c.dom.NodeList
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.XMLConstants
import javax.xml.namespace.NamespaceContext
import javax.xml.parsers.DocumentBuilderFactory
import javax.xml.xpath.XPathConstants
import javax.xml.xpath.XPathFactory

/**
 * `xpath` assertion (FR-SOAP): [Assertion.path] is an XPath 1.0 expression evaluated on the XML response body.
 *
 * Prefixes are the ones the document itself declares (`//soap:Body/m:Price`), so no namespace table is needed; use
 * `local-name()` when the document uses default namespaces. Ops: `exists`, `notExists`, `count` handling via `length`,
 * otherwise the string value of the first match is compared with the usual operators (eq ne gt … contains matches …).
 * The parser never loads DTDs or external entities.
 */
internal object XPathAssertion {
    fun evaluate(a: Assertion, label: String, body: String): ScriptTest {
        val path = a.path ?: return ScriptTest(label, false, "xpath assertion needs a path")
        val doc = try { parse(body) } catch (e: Exception) { return ScriptTest(label, false, "response body is not XML: ${e.message?.take(100)}") }
        val xp = XPathFactory.newInstance().newXPath().apply { namespaceContext = DocNamespaces(doc) }
        val nodes: NodeList? = try { xp.evaluate(path, doc, XPathConstants.NODESET) as NodeList } catch (e: Exception) { null }
        val value: String = if (nodes != null) {
            when (a.op) {
                "exists" -> return result(label, nodes.length > 0, "$path matched nothing")
                "notExists" -> return result(label, nodes.length == 0, "$path exists")
                "length" -> nodes.length.toString().let { n -> return result(label, n == a.value?.trim(), "expected $path to match ${a.value} node(s) but matched $n") }
            }
            if (nodes.length == 0) return ScriptTest(label, false, "$path matched nothing")
            nodes.item(0).textContent.orEmpty()
        } else {
            // Not a node-set expression (count(...), string(...), boolean): evaluate as a string.
            try { xp.evaluate(path, doc) } catch (e: Exception) { return ScriptTest(label, false, "bad XPath: ${(e.cause ?: e).message?.take(120)}") }
        }
        val r = AssertionEngine.evaluate(a.copy(type = "body", path = null), AssertionTarget(0, emptyList(), value, 0))
        return ScriptTest(label, r.passed, if (r.passed) null else r.message.replace("body", path))
    }

    private fun result(label: String, ok: Boolean, message: String) = ScriptTest(label, ok, if (ok) null else message)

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

    /** Prefix → namespace as declared anywhere in the document (first declaration wins). */
    private class DocNamespaces(doc: Document) : NamespaceContext {
        private val map = LinkedHashMap<String, String>()
        init { collect(doc.documentElement) }
        private fun collect(e: Element?) {
            if (e == null) return
            val attrs = e.attributes
            for (i in 0 until attrs.length) {
                val at = attrs.item(i)
                if (at.nodeName.startsWith("xmlns:")) map.putIfAbsent(at.nodeName.substring(6), at.nodeValue)
            }
            var c: Node? = e.firstChild
            while (c != null) { if (c is Element) collect(c); c = c.nextSibling }
        }
        override fun getNamespaceURI(prefix: String?): String = map[prefix] ?: XMLConstants.NULL_NS_URI
        override fun getPrefix(namespaceURI: String?): String? = map.entries.firstOrNull { it.value == namespaceURI }?.key
        override fun getPrefixes(namespaceURI: String?): Iterator<String> = map.filterValues { it == namespaceURI }.keys.iterator()
    }
}
