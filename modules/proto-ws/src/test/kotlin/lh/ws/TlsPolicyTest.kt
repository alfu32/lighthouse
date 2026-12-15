package lh.ws

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.exec.TlsFailureReason
import lh.model.TlsPolicy
import lh.model.WsMessage
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-TLS: WebSocket connections follow the trust policy carried by the request. */
class TlsPolicyTest {
    private val tmp: Path = Files.createTempDirectory("lh-ws-tls")
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("ws test ca").build()
    private fun leaf(san: String = "127.0.0.1") = HeldCertificate.Builder().commonName("leaf").addSubjectAlternativeName(san).signedBy(ca).build()
    private fun selfSigned() = HeldCertificate.Builder().commonName("dev").addSubjectAlternativeName("127.0.0.1").build()
    private fun expired(): HeldCertificate {
        val now = System.currentTimeMillis()
        return HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").signedBy(ca).validityInterval(now - 3 * 86_400_000L, now - 86_400_000L).build()
    }
    private fun pem(name: String, c: HeldCertificate) = tmp.resolve(name).also { Files.writeString(it, c.certificatePem()) }.toString()

    private fun server(cert: HeldCertificate, block: (MockWebServer) -> Unit) {
        val s = MockWebServer()
        s.useHttps(HandshakeCertificates.Builder().heldCertificate(cert).build().sslSocketFactory())
        s.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        try { block(s) } finally { s.close() }
    }

    private fun run(s: MockWebServer, policy: TlsPolicy?, engine: WebSocketEngine = WebSocketEngine(), reconnect: Boolean = false): List<ExecEvent> {
        s.enqueueWs(EchoListener())
        val spec = spec("wss://127.0.0.1:${s.port}/ws") { it.copy(messages = listOf(WsMessage(payload = "s")), expectCount = 1, autoReconnect = reconnect, reconnectMaxAttempts = 3, reconnectBackoffMs = 5_000) }
        return runBlocking { engine.execute(req(spec).copy(tls = policy)).toList() }
    }

    private fun List<ExecEvent>.assertEcho() { assertNull(failure, toString()); assertEquals(listOf("echo:s"), messages.inText()) }

    @Test fun `default policy fails with the reason and the chain`() {
        val cases = listOf(selfSigned() to TlsFailureReason.SELF_SIGNED, leaf() to TlsFailureReason.UNKNOWN_ISSUER)
        for ((cert, reason) in cases) server(cert) { s ->
            val f = assertNotNull(run(s, TlsPolicy.DEFAULT).failure)
            assertEquals(reason, f.tls?.reason, f.error)
            assertEquals(lh.tls.CertUtil.sha256(cert.certificate), f.tls!!.chain.first().sha256)
            assertTrue(f.error.contains("lh tls trust 127.0.0.1:${s.port}") && !f.error.contains('\n'), f.error)
        }
        val trustCa = TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))
        server(expired()) { s -> assertEquals(TlsFailureReason.EXPIRED, run(s, trustCa).failure?.tls?.reason) }
        server(leaf("other.example")) { s -> assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, run(s, trustCa).failure?.tls?.reason) }
    }

    @Test fun `an untrusted certificate is reported at once even with auto reconnect`() {
        server(selfSigned()) { s ->
            val started = System.nanoTime()
            val events = run(s, TlsPolicy.DEFAULT, reconnect = true)
            assertNotNull(events.failure?.tls)
            assertTrue((System.nanoTime() - started) / 1_000_000 < 4_000, "no reconnect backoff was waited")
            assertTrue(events.logs.none { it.contains("reconnecting") }, events.logs.toString())
        }
    }

    @Test fun `trusted certificates and verify off`() {
        server(leaf()) { s -> run(s, TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))).assertEcho() }
        for (cert in listOf(selfSigned(), expired(), leaf("other.example"))) {
            val exact = TlsPolicy(trustedCerts = listOf(pem("leaf-${cert.certificate.serialNumber}.pem", cert)))
            server(cert) { s -> run(s, exact).assertEcho() }
            server(selfSigned()) { s -> assertNotNull(run(s, exact).failure?.tls, "a changed certificate fails again") }
            server(cert) { s -> run(s, TlsPolicy(verify = false)).assertEcho() }
        }
    }

    @Test fun `request policy wins over engine configuration`() {
        val cert = selfSigned()
        val lenient = WebSocketEngine(WsEngineConfig(tls = lh.http.TlsOptions(verify = false)))
        server(cert) { s -> assertNotNull(run(s, TlsPolicy.DEFAULT, lenient).failure?.tls) }
        server(cert) { s -> run(s, null, lenient).assertEcho() }
        val based = WebSocketEngine(WsEngineConfig(trust = TlsPolicy(trustedCerts = listOf(pem("self.pem", cert)))))
        server(cert) { s -> run(s, null, based).assertEcho() }
    }
}
