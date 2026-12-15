package lh.http

import mockwebserver3.MockResponse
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

/** FR-TLS: the trust policy carried by the request (resolved by the runner) decides; failures carry the certificate chain. */
class TlsPolicyTest {
    private val tmp: Path = Files.createTempDirectory("lh-tls-policy")

    private fun server(held: HeldCertificate, vararg intermediates: HeldCertificate): MockWebServer {
        val hc = HandshakeCertificates.Builder().heldCertificate(held, *intermediates.map { it.certificate }.toTypedArray()).build()
        return MockWebServer().apply { useHttps(hc.sslSocketFactory()); start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
    }
    private fun url(s: MockWebServer) = "https://127.0.0.1:${s.port}/"
    private fun pem(name: String, c: HeldCertificate) = tmp.resolve(name).also { Files.writeString(it, c.certificatePem()) }.toString()
    private fun run(e: HttpEngine, s: MockWebServer, policy: lh.model.TlsPolicy?, options: lh.model.HttpOptions = lh.model.HttpOptions()) =
        e.run(req(url(s), options = options).copy(tls = policy))

    private val ca = HeldCertificate.Builder().certificateAuthority(0).commonName("LH Test CA").build()
    private fun leaf(san: String = "127.0.0.1") = HeldCertificate.Builder().addSubjectAlternativeName(san).commonName("leaf").signedBy(ca).build()
    private fun selfSigned() = HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").commonName("dev").build()
    private fun expired(): HeldCertificate {
        val now = System.currentTimeMillis()
        return HeldCertificate.Builder().addSubjectAlternativeName("127.0.0.1").signedBy(ca).validityInterval(now - 3 * 86_400_000L, now - 86_400_000L).build()
    }

    @Test fun `failures carry reason chain and a one-line fix`() {
        val engine = HttpEngine()
        val cases = listOf(
            selfSigned() to lh.exec.TlsFailureReason.SELF_SIGNED,
            leaf() to lh.exec.TlsFailureReason.UNKNOWN_ISSUER,
        )
        for ((cert, reason) in cases) {
            val s = server(cert)
            try {
                val f = run(engine, s, lh.model.TlsPolicy.DEFAULT).failure!!
                assertEquals(reason, f.tls!!.reason)
                assertEquals(lh.tls.CertUtil.sha256(cert.certificate), f.tls!!.chain.first().sha256)
                assertEquals(s.port, f.tls!!.port)
                assertTrue(!f.error.contains('\n') && f.error.contains("lh tls trust 127.0.0.1:${s.port}"), f.error)
            } finally { s.close() }
        }
        val trustCa = lh.model.TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))
        val s1 = server(expired()); val s2 = server(leaf("other.example"))
        try {
            assertEquals(lh.exec.TlsFailureReason.EXPIRED, run(engine, s1, trustCa).failure!!.tls!!.reason)
            assertEquals(lh.exec.TlsFailureReason.HOSTNAME_MISMATCH, run(engine, s2, trustCa).failure!!.tls!!.reason)
        } finally { s1.close(); s2.close() }
    }

    @Test fun `trusted certificates accept a CA-signed server and an exact leaf`() {
        val engine = HttpEngine()
        val good = leaf()
        val s = server(good)
        try {
            s.enqueue(ok()); s.enqueue(ok())
            assertEquals(200, run(engine, s, lh.model.TlsPolicy(trustedCerts = listOf(pem("ca.pem", ca)))).response.status)
            // directory entry
            val d = Files.createDirectory(tmp.resolve("cas")); Files.writeString(d.resolve("ca.crt"), ca.certificatePem())
            assertEquals(200, run(engine, s, lh.model.TlsPolicy(trustedCerts = listOf(d.toString()))).response.status)
        } finally { s.close() }
        for (cert in listOf(selfSigned(), expired(), leaf("other.example"))) {
            val exact = lh.model.TlsPolicy(trustedCerts = listOf(pem("leaf-${cert.certificate.serialNumber}.pem", cert)))
            val a = server(cert); val b = server(selfSigned())
            try {
                a.enqueue(ok())
                assertEquals(200, run(engine, a, exact).response.status)
                assertNotNull(run(engine, b, exact).failure?.tls, "a different certificate is not trusted")
            } finally { a.close(); b.close() }
        }
    }

    @Test fun `verify off accepts everything and warns`() {
        val engine = HttpEngine()
        for (cert in listOf(selfSigned(), expired(), leaf("other.example"))) {
            val s = server(cert)
            try {
                s.enqueue(ok())
                assertEquals(200, run(engine, s, lh.model.TlsPolicy(verify = false)).response.status)
                s.enqueue(ok())
                val direct = run(engine, s, null, lh.model.HttpOptions(verifyTls = false))
                assertEquals(200, direct.response.status)
                assertTrue(direct.logs().any { it == lh.model.TlsPolicy.VERIFY_DISABLED_WARNING })
            } finally { s.close() }
        }
    }

    @Test fun `request policy wins over engine configuration and request options layer without one`() {
        val cert = selfSigned()
        val s = server(cert)
        try {
            s.enqueue(ok()); s.enqueue(ok()); s.enqueue(ok())
            val lenient = HttpEngine(HttpEngineConfig(tls = TlsOptions(verify = false)))
            assertNotNull(run(lenient, s, lh.model.TlsPolicy.DEFAULT).failure?.tls)
            assertEquals(200, run(lenient, s, null).response.status)
            val strict = HttpEngine()
            // no resolved policy: the request's own options apply (direct engine use, e.g. scripts)
            assertEquals(200, run(strict, s, null, lh.model.HttpOptions(tls = lh.model.TlsConfig(trustedCerts = listOf(pem("self.pem", cert))))).response.status)
            assertEquals(200, run(strict, s, null, lh.model.HttpOptions(tls = lh.model.TlsConfig(verify = false))).response.status)
            assertNotNull(run(strict, s, null, lh.model.HttpOptions(verifyTls = false, tls = lh.model.TlsConfig(verify = true))).failure?.tls, "tls.verify beats the shorthand")
            // engine-level base policy
            val based = HttpEngine(HttpEngineConfig(trust = lh.model.TlsPolicy(trustedCerts = listOf(pem("self2.pem", cert)))))
            s.enqueue(ok())
            assertEquals(200, run(based, s, null).response.status)
        } finally { s.close() }
    }

    @Test fun `redirect to an untrusted https server reports that server`() {
        val plain = MockWebServer().apply { start(java.net.InetAddress.getByName("127.0.0.1"), 0) }
        val s = server(selfSigned())
        try {
            plain.enqueue(MockResponse.Builder().code(302).addHeader("Location", url(s)).build())
            val f = HttpEngine().run(req("http://127.0.0.1:${plain.port}/")).failure!!
            assertEquals(s.port, f.tls?.port, f.error)
        } finally { plain.close(); s.close() }
    }
}
