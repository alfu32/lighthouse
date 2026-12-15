package lh.sse

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import lh.exec.Direction
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.exec.TlsFailureReason
import lh.model.Request
import lh.model.SseSpec
import lh.model.TlsPolicy
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path

/** FR-TLS: event streams follow the trust policy carried by the request. */
class SseTlsTest {
    @TempDir lateinit var tmp: Path
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("sse test ca").build()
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

    private fun run(s: MockWebServer, policy: TlsPolicy?, reconnect: Boolean = false): List<ExecEvent> {
        s.enqueue(MockResponse.Builder().code(200).addHeader("Content-Type", "text/event-stream").body("data: one\n\n").build())
        val spec = SseSpec(url = "https://127.0.0.1:${s.port}/events", autoReconnect = reconnect, maxEvents = 1)
        return runBlocking { withTimeout(30_000) { SseEngine().execute(ResolvedRequest(Request(name = "t", protocol = "sse", sse = spec), emptyMap(), policy)).toList() } }
    }

    private fun List<ExecEvent>.failure() = filterIsInstance<ExecEvent.Failed>().singleOrNull()
    private fun List<ExecEvent>.assertOne() {
        assertNull(failure(), toString())
        assertEquals(listOf("one"), filterIsInstance<ExecEvent.Message>().filter { it.direction == Direction.IN }.map { String(it.payload) })
    }

    @Test
    fun `default policy fails with the reason and the chain`() {
        for ((cert, reason) in listOf(selfSigned() to TlsFailureReason.SELF_SIGNED, leaf() to TlsFailureReason.UNKNOWN_ISSUER)) server(cert) { s ->
            val f = run(s, TlsPolicy.DEFAULT, reconnect = true).failure()
            assertNotNull(f)
            assertEquals(reason, f!!.tls?.reason, f.error)
            assertEquals(lh.tls.CertUtil.sha256(cert.certificate), f.tls!!.chain.first().sha256)
            assertTrue(f.error.contains("lh tls trust 127.0.0.1:${s.port}"), f.error)
        }
        // no policy on the request: the client's own default (still verifying)
        server(selfSigned()) { s -> assertNotNull(run(s, null).failure()?.tls) }
        val trustCa = TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))
        server(expired()) { s -> assertEquals(TlsFailureReason.EXPIRED, run(s, trustCa).failure()?.tls?.reason) }
        server(leaf("other.example")) { s -> assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, run(s, trustCa).failure()?.tls?.reason) }
    }

    @Test
    fun `trusted certificates and verify off`() {
        server(leaf()) { s -> run(s, TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))).assertOne() }
        for (cert in listOf(selfSigned(), expired(), leaf("other.example"))) {
            val exact = TlsPolicy(trustedCerts = listOf(pem("leaf-${cert.certificate.serialNumber}.pem", cert)))
            server(cert) { s -> run(s, exact).assertOne() }
            server(selfSigned()) { s -> assertNotNull(run(s, exact).failure()?.tls, "a changed certificate fails again") }
            server(cert) { s -> run(s, TlsPolicy(verify = false)).assertOne() }
        }
    }

    @Test
    fun `interactive session reports the failure with the chain`() {
        server(selfSigned()) { s ->
            val signals = runBlocking {
                withTimeout(30_000) { SseClient().stream(SseSpec(url = "https://127.0.0.1:${s.port}/events"), tls = TlsPolicy.DEFAULT).toList() }
            }
            val failed = signals.filterIsInstance<SseSignal.Failed>().single()
            assertEquals(TlsFailureReason.SELF_SIGNED, failed.tls?.reason)
        }
    }
}
