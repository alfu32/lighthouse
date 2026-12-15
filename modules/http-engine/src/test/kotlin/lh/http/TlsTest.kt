package lh.http

import mockwebserver3.MockWebServer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class TlsTest {
    private val tmp: Path = Files.createTempDirectory("lh-tls")
    private fun server(serverCert: HeldCertificate, clientCa: HeldCertificate? = null, require: Boolean = false): MockWebServer {
        val b = HandshakeCertificates.Builder().heldCertificate(serverCert)
        if (clientCa != null) b.addTrustedCertificate(clientCa.certificate)
        val s = MockWebServer()
        s.protocolNegotiationEnabled = false
        s.useHttps(b.build().sslSocketFactory())
        if (require) s.requireClientAuth()
        s.start(java.net.InetAddress.getByName("127.0.0.1"), 0)
        return s
    }
    private fun cert(vararg san: String) = HeldCertificate.Builder().apply { san.forEach { addSubjectAlternativeName(it) } }.build()
    private fun url(s: MockWebServer) = "https://127.0.0.1:${s.port}/"
    private fun write(name: String, text: String) = tmp.resolve(name).also { Files.writeString(it, text) }

    @Test fun `self-signed server is rejected by default and accepted with verify off`() {
        val s = server(cert("127.0.0.1"))
        try {
            s.enqueue(ok())
            HttpEngine().run(req(url(s))).assertTlsFailure()
            val r = HttpEngine(HttpEngineConfig(tls = TlsOptions(verify = false))).run(req(url(s))).response
            assertEquals(200, r.status)
            assertTrue(r.timings.tlsMs >= 0)
        } finally { s.close() }
    }

    @Test fun `verify off also skips hostname verification`() {
        val s = server(cert("some-other-host.example"))
        try {
            s.enqueue(ok())
            assertEquals(200, HttpEngine(HttpEngineConfig(tls = TlsOptions(verify = false))).run(req(url(s))).response.status)
        } finally { s.close() }
    }

    @Test fun `custom CA bundle is trusted and hostname still enforced`() {
        val good = cert("127.0.0.1"); val wrongName = cert("not-localhost.example")
        val ca = write("ca.pem", good.certificatePem())
        val s1 = server(good); val s2 = server(wrongName)
        try {
            s1.enqueue(ok()); s2.enqueue(ok())
            val e = HttpEngine(HttpEngineConfig(tls = TlsOptions(caCertPem = listOf(ca))))
            assertEquals(200, e.run(req(url(s1))).response.status)
            assertTrue(e.run(req(url(s2))).failure != null)
        } finally { s1.close(); s2.close() }
    }

    @Test fun `empty CA bundle is a configuration error`() {
        val f = write("empty.pem", "nothing")
        val ex = runCatching { HttpEngine(HttpEngineConfig(tls = TlsOptions(caCertPem = listOf(f)))) }.exceptionOrNull()
        assertNotNull(ex)
    }

    private class Mtls {
        val serverCert = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").build()
        val clientCa = HeldCertificate.Builder().certificateAuthority(0).build()
        val clientCert = HeldCertificate.Builder().signedBy(clientCa).rsa2048().commonName("lh-client").build()
    }

    @Test fun `mTLS with PEM cert and PKCS8 or PKCS1 key`() {
        val m = Mtls(); val s = server(m.serverCert, m.clientCa, require = true)
        try {
            val ca = write("ca.pem", m.serverCert.certificatePem())
            val chain = write("chain.pem", m.clientCert.certificatePem() + m.clientCa.certificatePem())
            for (key in listOf(m.clientCert.privateKeyPkcs8Pem(), m.clientCert.privateKeyPkcs1Pem())) {
                s.enqueue(ok())
                val tls = TlsOptions(caCertPem = listOf(ca), clientCerts = listOf(ClientCertificate(certPem = chain, keyPem = write("k.pem", key))))
                assertEquals(200, HttpEngine(HttpEngineConfig(tls = tls)).run(req(url(s))).response.status)
                assertEquals("CN=lh-client", s.take().handshake!!.peerCertificates.first().let { (it as java.security.cert.X509Certificate).subjectX500Principal.name })
            }
        } finally { s.close() }
    }

    @Test fun `mTLS with PKCS12`() {
        val m = Mtls(); val s = server(m.serverCert, m.clientCa, require = true)
        try {
            val ks = KeyStore.getInstance("PKCS12").apply { load(null, null) }
            ks.setKeyEntry("c", m.clientCert.keyPair.private, "pw".toCharArray(), arrayOf(m.clientCert.certificate, m.clientCa.certificate))
            val p12 = tmp.resolve("c.p12").also { p -> Files.newOutputStream(p).use { ks.store(it, "pw".toCharArray()) } }
            s.enqueue(ok())
            val tls = TlsOptions(caCertPem = listOf(write("ca.pem", m.serverCert.certificatePem())), clientCerts = listOf(ClientCertificate(pkcs12 = p12, password = "pw")))
            assertEquals(200, HttpEngine(HttpEngineConfig(tls = tls)).run(req(url(s))).response.status)
        } finally { s.close() }
    }

    @Test fun `missing client cert fails the handshake`() {
        val m = Mtls(); val s = server(m.serverCert, m.clientCa, require = true)
        try {
            val tls = TlsOptions(caCertPem = listOf(write("ca.pem", m.serverCert.certificatePem())))
            assertTrue(HttpEngine(HttpEngineConfig(tls = tls)).run(req(url(s))).failure != null)
        } finally { s.close() }
    }

    @Test fun `client cert is selected per host`() {
        val m = Mtls(); val s = server(m.serverCert, m.clientCa, require = true)
        try {
            val other = HeldCertificate.Builder().commonName("untrusted").build()
            val good = write("good.pem", m.clientCert.certificatePem()); val goodKey = write("good.key", m.clientCert.privateKeyPkcs8Pem())
            val bad = write("bad.pem", other.certificatePem()); val badKey = write("bad.key", other.privateKeyPkcs8Pem())
            val tls = TlsOptions(
                caCertPem = listOf(write("ca.pem", m.serverCert.certificatePem())),
                clientCerts = listOf(
                    ClientCertificate(host = "*.nomatch.example", certPem = bad, keyPem = badKey),
                    ClientCertificate(host = "127.0.0.1", certPem = good, keyPem = goodKey),
                ),
            )
            s.enqueue(ok())
            assertEquals(200, HttpEngine(HttpEngineConfig(tls = tls)).run(req(url(s))).response.status)
        } finally { s.close() }
    }

    @Test fun `protocol version restriction is honoured`() {
        val c = cert("127.0.0.1"); val s = server(c)
        try {
            s.enqueue(ok())
            val tls = TlsOptions(caCertPem = listOf(write("ca.pem", c.certificatePem())), protocols = listOf("TLSv1.2"))
            assertEquals(200, HttpEngine(HttpEngineConfig(tls = tls)).run(req(url(s))).response.status)
            assertEquals("TLS_1_2", s.take().handshake!!.tlsVersion.name)
        } finally { s.close() }
    }
}
