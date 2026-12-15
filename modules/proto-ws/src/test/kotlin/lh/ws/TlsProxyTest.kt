package lh.ws

import lh.http.ProxyOptions
import lh.http.ProxyType
import lh.http.TlsOptions
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TlsProxyTest {
    private fun httpsServer(block: (MockWebServer, HeldCertificate) -> Unit) {
        val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("lh test ca").build()
        val leaf = HeldCertificate.Builder().commonName("127.0.0.1").addSubjectAlternativeName("127.0.0.1").signedBy(ca).build()
        val server = HandshakeCertificates.Builder().heldCertificate(leaf, ca.certificate).build()
        val s = MockWebServer()
        s.useHttps(server.sslSocketFactory())
        s.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try { block(s, ca) } finally { s.close() }
    }

    private fun MockWebServer.wssUrl() = "wss://127.0.0.1:$port/ws"

    @Test fun `wss with an untrusted certificate fails with a TLS error`() = runTest {
        httpsServer { s, _ ->
            s.enqueueWs(EchoListener())
            val events = kotlinx.coroutines.runBlocking { WebSocketEngine().run(spec(s.wssUrl())) }
            val f = assertNotNull(events.failure, events.toString())
            assertNotNull(f.tls, f.error)
            assertTrue(f.error.contains("lh tls trust 127.0.0.1:${s.port}"), f.error)
        }
    }

    @Test fun `wss succeeds when verification is disabled`() = runTest {
        httpsServer { s, _ ->
            s.enqueueWs(EchoListener())
            val engine = WebSocketEngine(WsEngineConfig(tls = TlsOptions(verify = false)))
            val events = kotlinx.coroutines.runBlocking { engine.run(spec(s.wssUrl()) { it.copy(messages = listOf(lh.model.WsMessage(payload = "s")), expectCount = 1) }) }
            assertNull(events.failure, events.toString())
            assertEquals(listOf("echo:s"), events.messages.inText())
        }
    }

    @Test fun `wss succeeds with a custom CA file`() = runTest {
        httpsServer { s, ca ->
            s.enqueueWs(EchoListener())
            val pem = Files.createTempFile("lh-ca", ".pem")
            try {
                Files.writeString(pem, ca.certificatePem())
                val engine = WebSocketEngine(WsEngineConfig(tls = TlsOptions(caCertPem = listOf(pem))))
                val events = kotlinx.coroutines.runBlocking { engine.run(spec(s.wssUrl()) { it.copy(messages = listOf(lh.model.WsMessage(payload = "s")), expectCount = 1) }) }
                assertNull(events.failure, events.toString())
                assertEquals(listOf("echo:s"), events.messages.inText())
            } finally { Files.deleteIfExists(pem) }
        }
    }

    @Test fun `cleartext ws goes through a manual HTTP proxy unless bypassed`() = runTest {
        withServer { proxy ->
            // The "proxy" is itself a WebSocket-capable server: it sees the absolute-form request OkHttp sends to HTTP proxies.
            proxy.enqueueWs(EchoListener())
            val cfg = WsEngineConfig(proxy = ProxyOptions.Manual(ProxyType.HTTP, "127.0.0.1", proxy.port))
            val events = WebSocketEngine(cfg).run(spec("ws://target.invalid:9/chat") { it.copy(idleTimeoutMs = 100) })
            assertNull(events.failure, events.toString())
            val r = proxy.take()
            assertTrue("target.invalid" in (r.headers["Host"] ?: ""), r.headers.toString())
        }
    }

    @Test fun `no-proxy list bypasses the proxy and ProxyOptions None connects directly`() = runTest {
        withServer { target ->
            target.enqueueWs(EchoListener()); target.enqueueWs(EchoListener())
            val deadProxyPort = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
            val viaNoProxyList = WsEngineConfig(proxy = ProxyOptions.Manual(ProxyType.HTTP, "127.0.0.1", deadProxyPort, noProxy = listOf("127.0.0.1")))
            assertNull(WebSocketEngine(viaNoProxyList).run(spec(target.wsUrl()) { it.copy(idleTimeoutMs = 100) }).failure)
            assertNull(WebSocketEngine(WsEngineConfig(proxy = ProxyOptions.None)).run(spec(target.wsUrl()) { it.copy(idleTimeoutMs = 100) }).failure)
            assertEquals(2, target.requestCount)
            // and an unbypassed dead proxy is a failure
            val dead = WsEngineConfig(proxy = ProxyOptions.Manual(ProxyType.HTTP, "127.0.0.1", deadProxyPort))
            assertNotNull(WebSocketEngine(dead).run(spec(target.wsUrl())).failure)
        }
    }

    @Test fun `client certificate matching uses the host pattern`() {
        assertTrue(hostMatches(null, "a.example.com"))
        assertTrue(hostMatches("*.example.com", "a.example.com"))
        assertTrue(hostMatches("api.example.com", "API.example.com"))
        assertTrue(!hostMatches("api.example.com", "b.example.com"))
    }

    @Suppress("unused") private val keep = MockResponse::class
}
