package lh.net

import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.exec.ResolvedRequest
import lh.exec.TlsFailureReason
import lh.model.NetSpec
import lh.model.NetTls
import lh.model.Request
import lh.model.TlsPolicy
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path

/** FR-TLS: raw TLS connections follow the trust policy carried by the request. */
class NetTlsPolicyTest {
    @TempDir lateinit var dir: Path
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("net test ca").build()
    private fun leaf(san: String = LOOP) = HeldCertificate.Builder().commonName("leaf").addSubjectAlternativeName(san).signedBy(ca).build()
    private fun expired(): HeldCertificate {
        val now = System.currentTimeMillis()
        return HeldCertificate.Builder().addSubjectAlternativeName(LOOP).signedBy(ca).validityInterval(now - 3 * 86_400_000L, now - 86_400_000L).build()
    }

    private fun run(port: Int, policy: TlsPolicy?, tls: NetTls = NetTls()): List<ExecEvent> {
        val spec = NetSpec(transport = "tls", host = LOOP, port = port, payload = "x", readUntil = "idle", timeoutMs = 3000, idleMs = 200, tls = tls)
        return runBlocking { NetEngine().execute(ResolvedRequest(Request(name = "t", protocol = "net", net = spec), emptyMap(), policy)).toList() }
    }
    private val List<ExecEvent>.failure get() = filterIsInstance<ExecEvent.Failed>().singleOrNull()
    private fun List<ExecEvent>.assertEcho() {
        assertNull(failure?.error)
        assertEquals("x", String(filterIsInstance<ExecEvent.Response>().single().response.body))
    }

    @Test
    fun defaultPolicyFailsWithReasonAndChain() {
        for ((cert, reason) in listOf(selfSigned() to TlsFailureReason.SELF_SIGNED, leaf() to TlsFailureReason.UNKNOWN_ISSUER)) TcpServer.echo(cert).use { srv ->
            val f = run(srv.port, TlsPolicy.DEFAULT).failure
            assertNotNull(f)
            assertEquals(reason, f!!.tls?.reason, f.error)
            assertEquals(lh.tls.CertUtil.sha256(cert.certificate), f.tls!!.chain.first().sha256)
            assertTrue(f.error.contains("lh tls trust $LOOP:${srv.port}") && !f.error.contains('\n'), f.error)
        }
        val trustCa = TlsPolicy(trustedCerts = listOf(writePem(dir, "ca.pem", ca).toString()))
        TcpServer.echo(expired()).use { srv -> assertEquals(TlsFailureReason.EXPIRED, run(srv.port, trustCa).failure?.tls?.reason) }
        TcpServer.echo(leaf("other.example")).use { srv -> assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, run(srv.port, trustCa).failure?.tls?.reason) }
    }

    @Test
    fun trustedCertificatesAndVerifyOff() {
        TcpServer.echo(leaf()).use { srv -> run(srv.port, TlsPolicy(trustedCerts = listOf(writePem(dir, "ca.pem", ca).toString()))).assertEcho() }
        for ((i, cert) in listOf(selfSigned(), expired(), leaf("other.example")).withIndex()) {
            val exact = TlsPolicy(trustedCerts = listOf(writePem(dir, "leaf$i.pem", cert).toString()))
            TcpServer.echo(cert).use { srv -> run(srv.port, exact).assertEcho() }
            TcpServer.echo(selfSigned()).use { srv -> assertNotNull(run(srv.port, exact).failure?.tls, "a changed certificate fails again") }
            TcpServer.echo(cert).use { srv -> run(srv.port, TlsPolicy(verify = false)).assertEcho() }
        }
    }

    @Test
    fun requestPolicyWinsOverTheSpec() {
        TcpServer.echo(selfSigned()).use { srv ->
            assertNotNull(run(srv.port, TlsPolicy.DEFAULT, NetTls(verify = false)).failure?.tls)
            run(srv.port, null, NetTls(verify = false)).assertEcho()
        }
    }
}
