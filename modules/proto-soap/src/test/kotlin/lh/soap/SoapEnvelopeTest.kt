package lh.soap

import lh.model.KeyValue
import lh.model.SoapSecurity
import lh.model.SoapSpec
import java.security.MessageDigest
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SoapEnvelopeTest {
    private val fixedNonce = ByteArray(16) { it.toByte() }
    private val now = Instant.parse("2026-01-02T03:04:05.678Z")
    private val builder = SoapEnvelopeBuilder({ now }, { fixedNonce })

    @Test fun `operation and parameters build a namespaced element with escaped values`() {
        val xml = builder.build(SoapSpec(url = "http://x", operation = "GetPrice", namespace = "urn:shop", parameters = listOf(
            KeyValue("item", "a<b&c"), KeyValue("skipped", "x", enabled = false), KeyValue("qty", "2"))))
        assertEquals("""<soap:Envelope xmlns:soap="http://schemas.xmlsoap.org/soap/envelope/"><soap:Body><GetPrice xmlns="urn:shop"><item>a&lt;b&amp;c</item><qty>2</qty></GetPrice></soap:Body></soap:Envelope>""", xml)
        val doc = SoapXml.parse(xml)
        assertEquals("urn:shop", doc.getElementsByTagNameNS("urn:shop", "GetPrice").item(0).namespaceURI)
    }

    @Test fun `prefixed operation declares its prefix and soap 1_2 uses the 2003 namespace`() {
        val xml = builder.build(SoapSpec(url = "http://x", version = "1.2", operation = "m:Ping", namespace = "urn:m"))
        assertTrue(xml.contains("""xmlns:soap="http://www.w3.org/2003/05/soap-envelope""""), xml)
        assertTrue(xml.contains("""<m:Ping xmlns:m="urn:m"></m:Ping>"""), xml)
    }

    @Test fun `invalid element names are rejected instead of producing broken xml`() {
        assertFailsWith<IllegalArgumentException> { builder.build(SoapSpec(url = "http://x", operation = "Get Price")) }
        assertFailsWith<IllegalArgumentException> { builder.build(SoapSpec(url = "http://x", operation = "Op", parameters = listOf(KeyValue("a><b", "1")))) }
        assertFailsWith<IllegalArgumentException> { builder.build(SoapSpec(url = "http://x")) }
    }

    @Test fun `body fragment is wrapped and soap headers are added`() {
        val xml = builder.build(SoapSpec(url = "http://x", body = "<a:Op xmlns:a=\"urn:a\"/>", soapHeaders = listOf("<t:Trace xmlns:t=\"urn:t\">1</t:Trace>", " ")))
        assertTrue(xml.contains("<soap:Header><t:Trace xmlns:t=\"urn:t\">1</t:Trace></soap:Header><soap:Body><a:Op xmlns:a=\"urn:a\"/></soap:Body>"), xml)
    }

    @Test fun `password text security header`() {
        val h = builder.security(SoapSecurity("alice", "p&ss", timestamp = true, timestampTtlSeconds = 60), "1.1")
        SoapXml.parse(h) // well-formed
        assertTrue(h.contains("<wsse:Username>alice</wsse:Username>"))
        assertTrue(h.contains("""<wsse:Password Type="${SoapEnvelopeBuilder.PW_TEXT}">p&amp;ss</wsse:Password>"""))
        assertTrue(h.contains("<wsu:Created>2026-01-02T03:04:05.678Z</wsu:Created><wsu:Expires>2026-01-02T03:05:05.678Z</wsu:Expires>"))
        assertTrue(h.contains("soap:mustUnderstand=\"1\""))
    }

    @Test fun `password digest is base64 sha1 of nonce created password`() {
        val h = builder.security(SoapSecurity("alice", "secret", passwordType = "digest", mustUnderstand = false), "1.2")
        val created = "2026-01-02T03:04:05.678Z"
        val expected = Base64.getEncoder().encodeToString(MessageDigest.getInstance("SHA-1").digest(fixedNonce + created.toByteArray() + "secret".toByteArray()))
        assertTrue(h.contains("""<wsse:Password Type="${SoapEnvelopeBuilder.PW_DIGEST}">$expected</wsse:Password>"""), h)
        assertTrue(h.contains(">${Base64.getEncoder().encodeToString(fixedNonce)}</wsse:Nonce>"))
        assertTrue(h.contains("<wsu:Created>$created</wsu:Created>"))
        assertTrue(!h.contains("secret"), "the clear password must not be sent with PasswordDigest")
        assertTrue(!h.contains("mustUnderstand"))
    }

    @Test fun `security is merged into a user written envelope`() {
        val sec = SoapSecurity("u", "p")
        val withHeader = builder.build(SoapSpec(url = "http://x", security = sec, envelope = "<s:Envelope xmlns:s=\"${SoapXml.NS_SOAP11}\"><s:Header><x/></s:Header><s:Body/></s:Envelope>"))
        assertTrue(withHeader.contains("<s:Header><x/><wsse:Security"), withHeader)
        val emptyHeader = builder.build(SoapSpec(url = "http://x", security = sec, envelope = "<s:Envelope xmlns:s=\"${SoapXml.NS_SOAP11}\"><s:Header/><s:Body/></s:Envelope>"))
        assertTrue(emptyHeader.contains("<s:Header><wsse:Security") && emptyHeader.contains("</wsse:Security></s:Header><s:Body/>"), emptyHeader)
        val noHeader = builder.build(SoapSpec(url = "http://x", security = sec, envelope = "<s:Envelope xmlns:s=\"${SoapXml.NS_SOAP11}\"><s:Body><a/></s:Body></s:Envelope>"))
        assertTrue(noHeader.contains("<s:Header><wsse:Security") && noHeader.contains("</s:Header><s:Body><a/>"), noHeader)
        listOf(withHeader, emptyHeader, noHeader).forEach { SoapXml.parse(it) }
        val untouched = "<s:Envelope xmlns:s=\"${SoapXml.NS_SOAP11}\">\n  <s:Body/>\n</s:Envelope>"
        assertEquals(untouched, builder.build(SoapSpec(url = "http://x", envelope = untouched)))
    }

    @Test fun `faults of both versions are recognised`() {
        val f11 = SoapFault.find("""<soap:Envelope xmlns:soap="${SoapXml.NS_SOAP11}"><soap:Body><soap:Fault><faultcode>soap:Client</faultcode><faultstring>Bad item</faultstring><detail><code>42</code></detail></soap:Fault></soap:Body></soap:Envelope>""")
        assertEquals(SoapFault("soap:Client", "Bad item", null, "42"), f11)
        val f12 = SoapFault.find("""<env:Envelope xmlns:env="${SoapXml.NS_SOAP12}"><env:Body><env:Fault><env:Code><env:Value>env:Sender</env:Value><env:Subcode><env:Value>m:Timeout</env:Value></env:Subcode></env:Code><env:Reason><env:Text xml:lang="en">Too slow</env:Text></env:Reason></env:Fault></env:Body></env:Envelope>""")
        assertNotNull(f12); assertEquals("env:Sender/m:Timeout", f12.code); assertEquals("Too slow", f12.reason)
        assertEquals("SOAP Fault env:Sender/m:Timeout: Too slow", f12.toString())
        assertNull(SoapFault.find("""<soap:Envelope xmlns:soap="${SoapXml.NS_SOAP11}"><soap:Body><r>Fault tolerant</r></soap:Body></soap:Envelope>"""))
        assertNull(SoapFault.find("not xml Fault"))
        assertNull(SoapFault.find("<html><body>Fault</body></html>"))
    }

    @Test fun `xml with a doctype or external entity is never parsed`() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/passwd">]><soap:Envelope xmlns:soap="${SoapXml.NS_SOAP11}"><soap:Body><soap:Fault><faultcode>c</faultcode><faultstring>&x;</faultstring></soap:Fault></soap:Body></soap:Envelope>"""
        assertFailsWith<Exception> { SoapXml.parse(xxe) }
        assertNull(SoapFault.find(xxe))
        assertEquals(xxe, SoapXml.pretty(xxe), "pretty-print leaves unparseable input alone")
    }

    @Test fun `pretty print indents and keeps text`() {
        val p = SoapXml.pretty("<a><b>1</b><c><d>x y</d></c></a>")
        assertEquals("<a>\n  <b>1</b>\n  <c>\n    <d>x y</d>\n  </c>\n</a>", p)
        assertEquals("not xml", SoapXml.pretty("not xml"))
    }
}
