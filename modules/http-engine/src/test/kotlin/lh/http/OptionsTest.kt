package lh.http

import lh.model.HttpOptions
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Response.redirects / Response.bodyFile and per-request HttpOptions overrides. */
class OptionsTest {
    private fun redirect(code: Int, to: String) = MockResponse.Builder().code(code).addHeader("Location", to).build()
    private fun route(s: MockWebServer, f: (RecordedRequest) -> MockResponse) {
        s.dispatcher = object : Dispatcher() { override fun dispatch(request: RecordedRequest) = f(request) }
    }

    @Test fun `response lists redirect hops in order and keeps the log events`() = withServer { s ->
        route(s) { when (it.url.encodedPath) { "/a" -> redirect(302, "/b"); "/b" -> redirect(301, "http://localhost:${s.port}/c"); else -> ok() } }
        val ev = HttpEngine().run(req(s.baseUrl("/a")))
        assertEquals(listOf(s.baseUrl("/b"), s.baseUrl("/c")), ev.response.redirects)
        assertEquals(2, ev.logs().count { it.startsWith("redirect:") })
    }

    @Test fun `no redirects gives empty list`() = withServer { s ->
        s.enqueue(ok()); assertEquals(emptyList(), HttpEngine().run(req(s.baseUrl())).response.redirects)
    }

    @Test fun `bodyFile is set only when spilled and matches the log`() = withServer { s ->
        val dir = Files.createTempDirectory("lh-spill"); val big = "y".repeat(4000)
        s.enqueue(ok(big)); s.enqueue(ok("small"))
        val e = HttpEngine(HttpEngineConfig(spillThresholdBytes = 500, previewBytes = 50, spillDir = dir))
        val ev = e.run(req(s.baseUrl()))
        val file = ev.response.bodyFile!!
        assertTrue(file.startsWith(dir.toAbsolutePath().toString()))
        assertContentEquals(big.toByteArray(), Files.readAllBytes(Path.of(file)))
        assertTrue(ev.logs().any { it.startsWith("body-file: $file") })
        assertNull(e.run(req(s.baseUrl())).response.bodyFile)
    }

    @Test fun `followRedirects override beats engine default both ways`() = withServer { s ->
        route(s) { if (it.url.encodedPath == "/r") redirect(302, "/end") else ok("end") }
        val off = HttpOptions(followRedirects = false)
        assertEquals(302, HttpEngine().run(req(s.baseUrl("/r"), options = off)).response.status)
        val on = HttpOptions(followRedirects = true)
        val ev = HttpEngine(HttpEngineConfig(followRedirects = false)).run(req(s.baseUrl("/r"), options = on))
        assertEquals("end", ev.response.text)
        assertEquals(302, HttpEngine(HttpEngineConfig(followRedirects = false)).run(req(s.baseUrl("/r"))).response.status)
    }

    @Test fun `maxRedirects override`() = withServer { s ->
        route(s) { redirect(302, "/loop") }
        val ev = HttpEngine().run(req(s.baseUrl("/loop"), options = HttpOptions(maxRedirects = 1)))
        assertContains(ev.failure!!.error, "Too many redirects (max 1)"); assertEquals(2, s.requestCount)
    }

    @Test fun `timeoutMs override is a total call timeout`() = withServer { s ->
        s.enqueue(MockResponse.Builder().headersDelay(3, TimeUnit.SECONDS).body("late").build())
        val t0 = System.nanoTime()
        val ev = HttpEngine().run(req(s.baseUrl(), options = HttpOptions(timeoutMs = 300)))
        assertContains(ev.failure!!.error.lowercase(), "timed out")
        assertTrue((System.nanoTime() - t0) / 1_000_000 < 2500)
    }

    @Test fun `timeoutMs does not affect other requests on the same engine`() = withServer { s ->
        val e = HttpEngine()
        s.enqueue(MockResponse.Builder().headersDelay(1, TimeUnit.SECONDS).body("slow").build())
        assertTrue(e.run(req(s.baseUrl(), options = HttpOptions(timeoutMs = 200))).failure != null)
        s.enqueue(MockResponse.Builder().headersDelay(600, TimeUnit.MILLISECONDS).body("slow").build())
        assertEquals("slow", e.run(req(s.baseUrl())).response.text)
    }

    private fun tlsServer(cert: HeldCertificate): MockWebServer {
        val s = MockWebServer()
        s.protocolNegotiationEnabled = false
        s.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        s.start()
        return s
    }

    @Test fun `verifyTls false override accepts a self-signed server`() {
        val s = tlsServer(HeldCertificate.Builder().addSubjectAlternativeName("localhost").build())
        try {
            s.enqueue(ok()); s.enqueue(ok())
            val e = HttpEngine(); val url = "https://localhost:${s.port}/"
            assertTrue(e.run(req(url)).failure!!.error.startsWith("TLS error"))
            assertEquals(200, e.run(req(url, options = HttpOptions(verifyTls = false))).response.status)
            // the override must not stick to the engine
            assertTrue(e.run(req(url)).failure != null)
        } finally { s.close() }
    }

    @Test fun `verifyTls true override enforces verification on a lenient engine and honours engine CA`() {
        val cert = HeldCertificate.Builder().addSubjectAlternativeName("localhost").build()
        val s = tlsServer(cert)
        try {
            s.enqueue(ok()); s.enqueue(ok())
            val url = "https://localhost:${s.port}/"
            val lenient = HttpEngine(HttpEngineConfig(tls = TlsOptions(verify = false)))
            assertEquals(200, lenient.run(req(url)).response.status)
            assertTrue(lenient.run(req(url, options = HttpOptions(verifyTls = true))).failure!!.error.startsWith("TLS error"))
            // verifyTls=true still uses the engine's CA bundle
            val ca = Files.createTempFile("ca", ".pem").also { Files.writeString(it, cert.certificatePem()) }
            val withCa = HttpEngine(HttpEngineConfig(tls = TlsOptions(verify = false, caCertPem = listOf(ca))))
            assertEquals(200, withCa.run(req(url, options = HttpOptions(verifyTls = true))).response.status)
        } finally { s.close() }
    }
}
