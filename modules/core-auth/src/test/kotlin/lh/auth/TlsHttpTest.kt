package lh.auth

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.runBlocking
import lh.exec.TlsFailureReason
import lh.model.TlsPolicy
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** FR-TLS: discovery and token calls on the JDK client judge the identity provider's certificate by the shared trust policy. */
class TlsHttpTest {
    private val tmp: Path = Files.createTempDirectory("lh-auth-tls")
    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("idp test ca").build()
    private fun leaf(san: String = "127.0.0.1") = HeldCertificate.Builder().commonName("idp").addSubjectAlternativeName(san).signedBy(ca).build()
    private fun selfSigned() = HeldCertificate.Builder().commonName("idp-dev").addSubjectAlternativeName("127.0.0.1").build()
    private fun pem(name: String, c: HeldCertificate) = tmp.resolve(name).also { Files.writeString(it, c.certificatePem()) }.toString()

    /** HTTPS identity provider stand-in: discovery document and a client-credentials token endpoint. */
    private fun idp(cert: HeldCertificate, block: (String) -> Unit) {
        val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
        server.httpsConfigurator = HttpsConfigurator(HandshakeCertificates.Builder().heldCertificate(cert).build().sslContext())
        val base = "https://127.0.0.1:${server.address.port}"
        fun reply(path: String, body: () -> String) = server.createContext(path) { ex ->
            ex.use {
                it.requestBody.readAllBytes()
                val bytes = body().toByteArray()
                it.responseHeaders.add("Content-Type", "application/json")
                it.sendResponseHeaders(200, bytes.size.toLong())
                it.responseBody.use { o -> o.write(bytes) }
            }
        }
        reply("/.well-known/openid-configuration") { """{"issuer":"$base","authorization_endpoint":"$base/authorize","token_endpoint":"$base/token","jwks_uri":"$base/jwks"}""" }
        reply("/token") { """{"access_token":"tok","token_type":"Bearer","expires_in":60}""" }
        server.start()
        try { block(base) } finally { server.stop(0) }
    }

    private fun discover(base: String, policy: TlsPolicy) = runBlocking { OidcDiscovery(JdkTokenHttp.withPolicy(policy)).discover(base) }
    private fun token(base: String, policy: TlsPolicy) = runBlocking {
        JdkTokenHttp.withPolicy(policy).send(TokenHttpRequest(url = "$base/token", headers = listOf("Content-Type" to "application/x-www-form-urlencoded"), body = "grant_type=client_credentials"))
    }

    @Test fun `untrusted identity provider fails with the chain and the fix`() {
        for ((cert, reason) in listOf(selfSigned() to TlsFailureReason.SELF_SIGNED, leaf() to TlsFailureReason.UNKNOWN_ISSUER)) idp(cert) { base ->
            val e = assertFailsWith<OAuthException> { token(base, TlsPolicy.DEFAULT) }
            assertEquals("tls_error", e.error)
            assertEquals(reason, e.tlsFailure?.reason, e.message)
            assertEquals(lh.tls.CertUtil.sha256(cert.certificate), e.tlsFailure!!.chain.first().sha256)
            assertTrue(e.message!!.contains("lh tls trust 127.0.0.1:"), e.message)
            assertEquals(reason, assertFailsWith<OAuthException> { discover(base, TlsPolicy.DEFAULT) }.tlsFailure?.reason)
        }
        idp(leaf("other.example")) { base ->
            val e = assertFailsWith<OAuthException> { token(base, TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))) }
            assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, e.tlsFailure?.reason, e.message)
        }
    }

    @Test fun `trusted certificates and verify off reach discovery and token endpoints`() {
        idp(leaf()) { base ->
            val trustCa = TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))
            assertEquals("$base/token", discover(base, trustCa).tokenEndpoint)
            assertEquals(200, token(base, trustCa).status)
        }
        val self = selfSigned()
        val exact = TlsPolicy(trustedCerts = listOf(pem("self.pem", self)))
        idp(self) { base -> assertEquals(200, token(base, exact).status); assertEquals("$base/token", discover(base, exact).tokenEndpoint) }
        idp(selfSigned()) { base -> assertTrue(assertFailsWith<OAuthException> { token(base, exact) }.tlsFailure != null, "a changed certificate fails again") }
        idp(leaf("other.example")) { base -> assertEquals(200, token(base, TlsPolicy(verify = false)).status) }
    }
}
