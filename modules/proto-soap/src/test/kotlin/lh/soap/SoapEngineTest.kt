package lh.soap

import lh.exec.ExecEvent
import lh.exec.ProtocolEngine
import lh.model.KeyValue
import lh.model.SoapAttachment
import lh.model.SoapSecurity
import lh.model.SoapSpec
import java.nio.file.Files
import java.util.Base64
import java.util.ServiceLoader
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SoapEngineTest {
    private val fault11 = Triple(500, "text/xml; charset=utf-8", """<soap:Envelope xmlns:soap="${SoapXml.NS_SOAP11}"><soap:Body><soap:Fault><faultcode>soap:Server</faultcode><faultstring>Out of stock</faultstring></soap:Fault></soap:Body></soap:Envelope>""")

    @Test fun `engine is registered for ServiceLoader`() {
        assertTrue(ServiceLoader.load(ProtocolEngine::class.java).any { it.id == "soap" && it is SoapEngine })
    }

    @Test fun `soap 1_1 call sends text xml with a quoted SOAPAction and returns the response`() {
        SoapServer { ok11("<m:GetPriceResponse xmlns:m=\"urn:shop\"><m:Price>9.5</m:Price></m:GetPriceResponse>") }.use { srv ->
            SoapEngine().use { engine ->
                val r = engine.run(SoapSpec(url = srv.url, action = "urn:shop#GetPrice", operation = "GetPrice", namespace = "urn:shop",
                    parameters = listOf(KeyValue("item", "apple")), headers = listOf(KeyValue("X-Trace", "t1"), KeyValue("X-Off", "no", enabled = false))))
                assertTrue(r.completed, r.events.toString()); assertNull(r.failed)
                assertEquals(200, r.response!!.status)
                assertTrue(r.body.contains("<m:Price>9.5</m:Price>"))
                val got = srv.received.single()
                assertEquals("\"urn:shop#GetPrice\"", got.header("SOAPAction"))
                assertTrue(got.header("Content-Type")!!.startsWith("text/xml"), got.header("Content-Type"))
                assertEquals("t1", got.header("X-Trace")); assertNull(got.header("X-Off"))
                assertTrue(got.text.contains("<GetPrice xmlns=\"urn:shop\"><item>apple</item></GetPrice>"), got.text)
                assertTrue(r.events.first() is ExecEvent.Started)
                assertTrue(r.logs.any { it.level == "debug" && it.text == "SOAP 1.1 urn:shop#GetPrice" })
            }
        }
    }

    @Test fun `soap 1_1 without an action still sends an empty quoted SOAPAction`() {
        SoapServer { ok11("<ok/>") }.use { srv ->
            SoapEngine().use { it.run(SoapSpec(url = srv.url, body = "<Ping/>")) }
            assertEquals("\"\"", srv.received.single().header("SOAPAction"))
        }
    }

    @Test fun `soap 1_2 puts the action into the content type and sends no SOAPAction`() {
        SoapServer { Triple(200, "application/soap+xml", """<env:Envelope xmlns:env="${SoapXml.NS_SOAP12}"><env:Body><ok/></env:Body></env:Envelope>""") }.use { srv ->
            SoapEngine().use { engine ->
                val r = engine.run(SoapSpec(url = srv.url, version = "1.2", action = "urn:do", body = "<Do/>"))
                assertTrue(r.completed)
                val got = srv.received.single()
                val ct = got.header("Content-Type")!!
                assertTrue(ct.startsWith("application/soap+xml") && ct.contains("action=\"urn:do\""), ct)
                assertNull(got.header("SOAPAction"))
                assertTrue(got.text.contains(SoapXml.NS_SOAP12))
            }
        }
    }

    @Test fun `user supplied content type and SOAPAction win`() {
        SoapServer { ok11("<ok/>") }.use { srv ->
            SoapEngine().use { it.run(SoapSpec(url = srv.url, action = "ignored", body = "<P/>", headers = listOf(KeyValue("Content-Type", "application/xml"), KeyValue("soapaction", "mine")))) }
            val got = srv.received.single()
            assertTrue(got.header("Content-Type")!!.startsWith("application/xml")); assertEquals("mine", got.header("SOAPAction"))
        }
    }

    @Test fun `a fault fails the request after the response was delivered`() {
        SoapServer { fault11 }.use { srv ->
            SoapEngine().use { engine ->
                val r = engine.run(SoapSpec(url = srv.url, body = "<Buy/>"))
                assertEquals(500, r.response!!.status)
                assertEquals("SOAP Fault soap:Server: Out of stock", r.failed!!.error)
                assertFalse(r.completed)
                assertTrue(r.events.indexOfFirst { it is ExecEvent.Response } < r.events.indexOfFirst { it is ExecEvent.Failed })
                assertTrue(r.logs.any { it.level == "warn" && it.text.contains("Out of stock") })
            }
        }
    }

    @Test fun `a fault with status 200 is still a fault and failOnFault false lets it through`() {
        SoapServer { fault11.copy(first = 200) }.use { srv ->
            SoapEngine().use { engine ->
                assertNotNull(engine.run(SoapSpec(url = srv.url, body = "<Buy/>")).failed)
                val lenient = engine.run(SoapSpec(url = srv.url, body = "<Buy/>", failOnFault = false))
                assertTrue(lenient.completed); assertNull(lenient.failed)
                assertTrue(lenient.logs.any { it.level == "warn" && it.text.startsWith("SOAP Fault") })
            }
        }
    }

    @Test fun `non soap error responses are plain http responses`() {
        SoapServer { Triple(404, "text/html", "<html><body>Not Found: Fault?</body></html>") }.use { srv ->
            SoapEngine().use { engine ->
                val r = engine.run(SoapSpec(url = srv.url, body = "<P/>"))
                assertEquals(404, r.response!!.status); assertTrue(r.completed); assertNull(r.failed)
            }
        }
    }

    @Test fun `ws-security header reaches the server`() {
        SoapServer { ok11("<ok/>") }.use { srv ->
            SoapEngine().use { it.run(SoapSpec(url = srv.url, body = "<P/>", security = SoapSecurity("bob", "pw", passwordType = "digest", timestamp = true))) }
            val text = srv.received.single().text
            SoapXml.parse(text)
            assertTrue(text.contains("<wsse:Username>bob</wsse:Username>") && text.contains("#PasswordDigest") && text.contains("<wsu:Timestamp"), text)
            assertFalse(text.contains(">pw<"))
        }
    }

    @Test fun `invalid requests fail before anything is sent`() {
        SoapServer { ok11("<ok/>") }.use { srv ->
            SoapEngine().use { engine ->
                val bad = engine.run(SoapSpec(url = srv.url, operation = "not a name"))
                assertTrue(bad.failed!!.error.contains("not a valid XML name")); assertNull(bad.response)
                assertNotNull(engine.run(SoapSpec(url = srv.url)).failed)
                assertNotNull(engine.run(SoapSpec(url = "", body = "<a/>")).failed)
                assertNotNull(engine.run(SoapSpec(url = srv.url, body = "<a/>", attachments = listOf(SoapAttachment("a1")))).failed)
            }
            assertTrue(srv.received.isEmpty())
        }
    }

    @Test fun `connection failure is reported as Failed`() {
        SoapEngine().use { engine ->
            val r = engine.run(SoapSpec(url = "http://127.0.0.1:1/ws", body = "<a/>"))
            assertNotNull(r.failed); assertNull(r.response)
        }
    }

    @Test fun `mtom attachments are sent as multipart related with xop includes`() {
        val binary = ByteArray(300) { (it * 7).toByte() }
        val file = Files.createTempFile("lh-soap-att", ".bin")
        try {
            Files.write(file, byteArrayOf(1, 2, 3, 0, -1))
            SoapServer { ok11("<ok/>") }.use { srv ->
                SoapEngine().use { engine ->
                    val r = engine.run(SoapSpec(url = srv.url, action = "urn:up", body = "<Upload><data>cid:doc1</data><more>cid:doc2</more></Upload>", attachments = listOf(
                        SoapAttachment("doc1", "image/png", base64 = Base64.getEncoder().encodeToString(binary)),
                        SoapAttachment("doc2", filePath = file.toString()))))
                    assertTrue(r.completed, r.events.toString())
                }
                val got = srv.received.single()
                val ct = got.header("Content-Type")!!
                assertTrue(ct.startsWith("multipart/related") && ct.contains("type=\"application/xop+xml\"") && ct.contains("start-info=\"text/xml\""), ct)
                assertEquals("\"urn:up\"", got.header("SOAPAction"))
                val boundary = Regex("boundary=\"([^\"]+)\"").find(ct)!!.groupValues[1]
                val latin = String(got.body, Charsets.ISO_8859_1)
                val parts = latin.split("--$boundary").drop(1).dropLast(1)
                assertEquals(3, parts.size)
                assertTrue(parts[0].contains("Content-Type: application/xop+xml") && parts[0].contains("<xop:Include xmlns:xop=\"http://www.w3.org/2004/08/xop/include\" href=\"cid:doc1\"/>"), parts[0])
                assertTrue(parts[0].contains("href=\"cid:doc2\"") && !parts[0].contains(">cid:doc1<"))
                fun payload(p: String) = p.substringAfter("\r\n\r\n").removeSuffix("\r\n").toByteArray(Charsets.ISO_8859_1)
                assertTrue(parts[1].contains("Content-ID: <doc1>") && parts[1].contains("Content-Type: image/png"))
                assertTrue(binary.contentEquals(payload(parts[1])))
                assertTrue(byteArrayOf(1, 2, 3, 0, -1).contentEquals(payload(parts[2])))
                assertEquals(SoapEngine.xmlPart(got.body, listOf("Content-Type" to ct)).let { SoapXml.parse(it).documentElement.localName }, "Envelope")
            }
        } finally { Files.deleteIfExists(file) }
    }

    @Test fun `prepare leaves no temp file behind after a run and a hostile response is not parsed`() {
        val xxe = """<?xml version="1.0"?><!DOCTYPE r [<!ENTITY x SYSTEM "file:///etc/hostname">]><soap:Envelope xmlns:soap="${SoapXml.NS_SOAP11}"><soap:Body><soap:Fault><faultcode>c</faultcode><faultstring>&x;</faultstring></soap:Fault></soap:Body></soap:Envelope>"""
        SoapServer { Triple(200, "text/xml", xxe) }.use { srv ->
            SoapEngine().use { engine ->
                val r = engine.run(SoapSpec(url = srv.url, body = "<a/>"))
                assertTrue(r.completed); assertNull(r.failed, "a DOCTYPE response is not parsed, so no fault is read from it")
                val p = engine.prepare(SoapSpec(url = srv.url, body = "<a>cid:x</a>", attachments = listOf(SoapAttachment("x", base64 = "AAEC"))))
                assertTrue(Files.exists(p.tempFile!!)); Files.delete(p.tempFile)
            }
        }
    }
}
