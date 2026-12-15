package lh.tls

import lh.exec.TlsFailureReason
import lh.model.TlsPolicy
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNotNull
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import javax.net.ssl.SSLException
import javax.net.ssl.SSLSocket

class TlsTrustTest {
    @TempDir lateinit var dir: Path

    private val none = SystemStoreProbe { emptyList() }

    /** Real handshake against [server] under [policy]; returns the failure, or null when the connection was accepted. */
    private fun connect(server: TlsTestServer, policy: TlsPolicy, host: String = "127.0.0.1", probe: SystemStoreProbe = none): lh.exec.TlsFailure? {
        val ctx = TlsTrust.context(policy, null, probe)
        Socket().use { raw ->
            raw.connect(InetSocketAddress("127.0.0.1", server.port), 5000)
            (ctx.socketFactory.createSocket(raw, host, server.port, true) as SSLSocket).use { ssl ->
                ctx.applyTo(ssl)
                ssl.soTimeout = 5000
                return try {
                    ssl.startHandshake()
                    assertEquals('h'.code, ssl.inputStream.read())
                    null
                } catch (e: SSLException) {
                    TlsErrors.failureOf(e, host, server.port) ?: throw AssertionError("not a trust failure: $e", e)
                }
            }
        }
    }

    private fun pem(name: String, c: HeldCertificate) = TestCerts.pemFile(dir, name, c).toString()

    @Test
    fun `self-signed certificate fails by default with a one-line fix`() {
        TlsTestServer(TestCerts.selfSigned()).use { s ->
            val f = connect(s, TlsPolicy.DEFAULT)!!
            assertEquals(TlsFailureReason.SELF_SIGNED, f.reason)
            assertEquals(1, f.chain.size)
            assertEquals(s.port, f.port)
            assertFalse(f.message.contains('\n'), f.message)
            assertTrue(f.message.contains("lh tls trust 127.0.0.1:${s.port}"), f.message)
            assertTrue(f.message.contains("--cacert") && f.message.contains("--insecure"), f.message)
            assertTrue(f.leaf!!.pem.startsWith("-----BEGIN CERTIFICATE-----"))
        }
    }

    @Test
    fun `certificate from an unknown authority fails and reports the whole chain`() {
        val inter = HeldCertificate.Builder().certificateAuthority(0).commonName("Test Intermediate").signedBy(TestCerts.ca).build()
        val leaf = TestCerts.signed(inter)
        TlsTestServer(leaf, inter).use { s ->
            val f = connect(s, TlsPolicy.DEFAULT)!!
            assertEquals(TlsFailureReason.UNKNOWN_ISSUER, f.reason)
            assertEquals(2, f.chain.size)
            assertEquals(CertUtil.sha256(leaf.certificate), f.chain[0].sha256)
            assertTrue(f.chain[1].subject.contains("Test Intermediate"))
        }
    }

    @Test
    fun `a listed CA is a trust anchor with normal validation`() {
        val caFile = pem("ca.pem", TestCerts.ca)
        val trusting = TlsPolicy(trustedCerts = listOf(caFile))
        TlsTestServer(TestCerts.signed()).use { s -> assertNull(connect(s, trusting)) }
        TlsTestServer(TestCerts.signed(TestCerts.otherCa)).use { s -> assertEquals(TlsFailureReason.UNKNOWN_ISSUER, connect(s, trusting)!!.reason) }
        TlsTestServer(TestCerts.expired()).use { s -> assertEquals(TlsFailureReason.EXPIRED, connect(s, trusting)!!.reason) }
        TlsTestServer(TestCerts.notYetValid()).use { s -> assertEquals(TlsFailureReason.NOT_YET_VALID, connect(s, trusting)!!.reason) }
        TlsTestServer(TestCerts.signed(san = "other.example")).use { s ->
            val f = connect(s, trusting)!!
            assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, f.reason)
            assertTrue(f.message.contains("other.example"), f.message)
        }
    }

    @Test
    fun `host names are checked against the name connected to`() {
        val trusting = TlsPolicy(trustedCerts = listOf(pem("ca.pem", TestCerts.ca)))
        TlsTestServer(TestCerts.signed(san = "api.example.test")).use { s ->
            assertNull(connect(s, trusting, host = "api.example.test"))
            assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, connect(s, trusting, host = "www.example.test")!!.reason)
        }
        TlsTestServer(TestCerts.signed(san = "*.example.test")).use { s ->
            assertNull(connect(s, trusting, host = "api.example.test"))
            assertNotNull(connect(s, trusting, host = "a.b.example.test"))
        }
    }

    @Test
    fun `a listed leaf is accepted outright and a changed certificate fails again`() {
        for ((name, cert) in listOf("self" to TestCerts.selfSigned(), "expired" to TestCerts.expired(null), "expired-ca" to TestCerts.expired(), "mismatch" to TestCerts.signed(san = "other.example"))) {
            val policy = TlsPolicy(trustedCerts = listOf(pem("$name.pem", cert)))
            TlsTestServer(cert).use { s -> assertNull(connect(s, policy), name) }
            // same subject, new key: no longer the trusted certificate
            TlsTestServer(TestCerts.selfSigned()).use { s -> assertNotNull(connect(s, policy), "$name: changed certificate") }
        }
    }

    @Test
    fun `verify off accepts everything`() {
        val off = TlsPolicy(verify = false)
        for (cert in listOf(TestCerts.selfSigned(), TestCerts.expired(), TestCerts.signed(san = "other.example"), TestCerts.signed(TestCerts.otherCa)))
            TlsTestServer(cert).use { s -> assertNull(connect(s, off)) }
    }

    @Test
    fun `operating system store is used only when switched on`() {
        val os = SystemStoreProbe { listOf(StoreSource("stand-in", SystemStores.inMemory(listOf(TestCerts.ca.certificate)), 1)) }
        val broken = SystemStoreProbe { listOf(StoreSource("Windows-ROOT", null, 0, "not available"), StoreSource("stand-in", SystemStores.inMemory(listOf(TestCerts.ca.certificate)), 1)) }
        TlsTestServer(TestCerts.signed()).use { s ->
            assertNull(connect(s, TlsPolicy.DEFAULT, probe = os))
            assertNull(connect(s, TlsPolicy.DEFAULT, probe = broken), "an unavailable store never breaks the others")
            assertEquals(TlsFailureReason.UNKNOWN_ISSUER, connect(s, TlsPolicy(useSystemStore = false), probe = os)!!.reason)
        }
        val report = TlsTrustReport.current(TlsPolicy.DEFAULT, broken)
        assertTrue(report.sources.first().anchors > 0, "Java trust store has anchors")
        assertTrue(report.lines().any { it.contains("Windows-ROOT") && it.contains("not available") })
        assertTrue(report.lines().any { it.contains("stand-in: 1 trusted") })
        assertTrue(TlsTrustReport.current(TlsPolicy(useSystemStore = false), os).lines().any { it.contains("switched off") })
    }

    @Test
    fun `real system store detection never throws`() {
        val stores = SystemStores.detect()
        val os = System.getProperty("os.name").lowercase()
        when {
            os.contains("win") -> assertTrue(stores.any { it.name.startsWith("Windows-ROOT") })
            os.contains("mac") -> assertTrue(stores.any { it.name.startsWith("KeychainStore") })
            else -> stores.forEach { assertTrue(it.error != null || it.anchors > 0, it.name) }
        }
        assertTrue(SystemStores.detect("Windows 11", emptyMap()).all { it.name.startsWith("Windows-ROOT") })
        assertTrue(SystemStores.detect("Mac OS X", emptyMap()).all { it.name.startsWith("KeychainStore") })
        // a policy using whatever was found still builds and validates
        assertNotNull(TlsTrust.context(TlsPolicy.DEFAULT))
    }

    @Test
    fun `check judges a chain without a connection`() {
        val leaf = TestCerts.signed(san = "api.example.test")
        val trusting = TlsPolicy(trustedCerts = listOf(pem("ca.pem", TestCerts.ca)))
        assertNull(TlsTrust.check(trusting, listOf(leaf.certificate), "api.example.test", 443, none))
        assertEquals(TlsFailureReason.HOSTNAME_MISMATCH, TlsTrust.check(trusting, listOf(leaf.certificate), "nope.test", 443, none)!!.reason)
        val f = TlsTrust.check(TlsPolicy.DEFAULT, listOf(leaf.certificate), "api.example.test", 443, none)!!
        assertEquals(TlsFailureReason.UNKNOWN_ISSUER, f.reason)
        assertTrue(f.message.contains("lh tls trust api.example.test`"), f.message)
        assertNull(TlsTrust.check(TlsPolicy(verify = false), listOf(leaf.certificate), "nope.test", 443, none))
    }

    @Test
    fun `inspector returns the chain and the verdict`() {
        val cert = TestCerts.selfSigned()
        TlsTestServer(cert).use { s ->
            val r = TlsInspector.inspect("127.0.0.1", s.port, TlsPolicy.DEFAULT, 5000, none)
            assertFalse(r.accepted)
            assertEquals(TlsFailureReason.SELF_SIGNED, r.failure!!.reason)
            assertEquals(CertUtil.sha256(cert.certificate), r.chain.single().sha256)
            assertTrue(r.chain.single().sans.contains("127.0.0.1"))
            assertTrue(r.protocol.startsWith("TLS"))
            assertTrue(TlsInspector.inspect("127.0.0.1", s.port, TlsPolicy(trustedCerts = listOf(pem("leaf.pem", cert))), 5000, none).accepted)
        }
        assertEquals("example.test" to 443, TlsInspector.parseTarget("example.test"))
        assertEquals("example.test" to 8443, TlsInspector.parseTarget("example.test:8443"))
        assertEquals("example.test" to 8443, TlsInspector.parseTarget("https://example.test:8443/path"))
        assertEquals("example.test" to 443, TlsInspector.parseTarget("wss://example.test/x"))
        assertEquals("::1" to 9000, TlsInspector.parseTarget("[::1]:9000"))
        assertThrows(IllegalArgumentException::class.java) { TlsInspector.parseTarget("host:port") }
    }

    @Test
    fun `certificate files in every supported format`() {
        val p = pem("ca.pem", TestCerts.ca)
        assertEquals(1, CertFiles.loadFile(Path.of(p)).size)
        val der = dir.resolve("ca.der").also { Files.write(it, TestCerts.ca.certificate.encoded) }
        assertEquals(TestCerts.ca.certificate, CertFiles.loadFile(der).single())
        val bundle = dir.resolve("bundle.crt").also { Files.writeString(it, TestCerts.ca.certificatePem() + TestCerts.otherCa.certificatePem()) }
        assertEquals(2, CertFiles.loadFile(bundle).size)
        for (type in listOf("PKCS12" to "store.p12", "JKS" to "store.jks")) {
            val ks = java.security.KeyStore.getInstance(type.first).also { it.load(null, null); it.setCertificateEntry("ca", TestCerts.ca.certificate) }
            val f = dir.resolve(type.second)
            Files.newOutputStream(f).use { ks.store(it, "changeit".toCharArray()) }
            assertEquals(TestCerts.ca.certificate, CertFiles.loadFile(f).single(), type.first)
        }
        val sub = Files.createDirectory(dir.resolve("cas"))
        TestCerts.pemFile(sub, "a.pem", TestCerts.ca); TestCerts.pemFile(sub, "b.crt", TestCerts.otherCa); Files.writeString(sub.resolve("notes.txt"), "x")
        assertEquals(2, CertFiles.loadEntry(sub).size)
        val junk = dir.resolve("junk.pem").also { Files.writeString(it, "not a certificate") }
        val e = assertThrows(IllegalArgumentException::class.java) { CertFiles.loadEntry(junk) }
        assertTrue(e.message!!.contains("junk.pem"), e.message)
        assertThrows(IllegalArgumentException::class.java) { CertFiles.loadEntry(dir.resolve("missing.pem")) }
        // a policy that lists an unreadable file fails with that message rather than silently trusting less
        assertThrows(IllegalArgumentException::class.java) { TlsTrust.context(TlsPolicy(trustedCerts = listOf(junk.toString())), null, none) }
    }
}
