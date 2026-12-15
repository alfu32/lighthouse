package lh.mock

import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.X509Certificate
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLHandshakeException
import javax.net.ssl.TrustManagerFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class TlsAndExamplesTest {
    @TempDir lateinit var tmp: Path

    private fun trusting(vararg certs: X509Certificate): HttpClient {
        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); certs.forEachIndexed { i, c -> setCertificateEntry("c$i", c) } }
        val tmf = TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, tmf.trustManagers, null) }
        return HttpClient.newBuilder().sslContext(ctx).version(HttpClient.Version.HTTP_1_1).build()
    }

    private fun get(c: HttpClient, url: String, headers: Map<String, String> = emptyMap()): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI(url))
        headers.forEach { (k, v) -> b.header(k, v) }
        return c.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    private fun cert(pem: String): X509Certificate =
        java.security.cert.CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate

    private val hello = """
        name: secure
        tls: {}
        routes:
          - match: { method: GET, path: /hello }
            response: { body: hi }
    """

    @Test fun selfSignedCertificateIsAValidServerCertificateForLoopback() {
        val m = MockTls.selfSigned(listOf("localhost", "127.0.0.1", "::1", "mock.test"))
        val c = m.chain.single()
        assertTrue(m.generated)
        assertEquals(3, c.version)
        assertEquals(c.subjectX500Principal, c.issuerX500Principal)
        c.checkValidity()
        c.verify(c.publicKey)
        assertEquals(-1, c.basicConstraints, "must not be a CA")
        val sans = c.subjectAlternativeNames.map { it[0] as Int to it[1].toString() }
        assertTrue((2 to "localhost") in sans && (2 to "mock.test") in sans, sans.toString())
        assertTrue((7 to "127.0.0.1") in sans, sans.toString())
        assertTrue(sans.any { it.first == 7 && it.second.contains(":") }, sans.toString())
        assertEquals(listOf("1.3.6.1.5.5.7.3.1"), c.extendedKeyUsage)
        assertTrue(m.certificatePem.startsWith("-----BEGIN CERTIFICATE-----\n") && m.certificatePem.endsWith("-----END CERTIFICATE-----\n"))
        assertEquals(c, cert(m.certificatePem))
    }

    @Test fun httpsMockServesOverTlsAndIsRejectedUntilItsCertificateIsTrusted() {
        MockManager(watchFiles = false).use { m ->
            val st = m.start(yaml(hello), tmp)
            assertTrue(st.tls); assertTrue(st.certificateGenerated)
            assertTrue(st.baseUrl!!.startsWith("https://127.0.0.1:"), st.baseUrl)
            val pem = assertNotNull(st.certificatePem)
            // default trust: the handshake fails, and the server keeps serving afterwards
            assertFailsWith<SSLHandshakeException> { get(HttpClient.newHttpClient(), st.baseUrl + "/hello") }
            val r = get(trusting(cert(pem)), st.baseUrl + "/hello")
            assertEquals(200, r.statusCode()); assertEquals("hi", r.body())
            // hostname verification passes for localhost as well
            assertEquals("hi", get(trusting(cert(pem)), "https://localhost:${st.port}/hello").body())
            assertEquals(2L, m.status("secure").requestsServed)
        }
    }

    @Test fun plainMockReportsNoTls() {
        MockManager(watchFiles = false).use { m ->
            val st = m.start(yaml("name: plain\nroutes:\n  - match: { path: /a }\n    response: { body: a }"), tmp)
            assertFalse(st.tls); assertNull(st.certificatePem)
            assertTrue(st.baseUrl!!.startsWith("http://"))
        }
    }

    @Test fun providedCertificateAndKeyAreServed() {
        val (certPem, keyPem) = MockTls.selfSignedPem(listOf("localhost", "127.0.0.1"), "fixture")
        Files.createDirectories(tmp.resolve("certs"))
        Files.writeString(tmp.resolve("certs/server.pem"), certPem)
        Files.writeString(tmp.resolve("certs/server.key"), keyPem)
        MockManager(watchFiles = false).use { m ->
            val st = m.start(yaml("name: own\ntls: { cert: certs/server.pem, key: certs/server.key }\nroutes:\n  - match: { path: /a }\n    response: { body: a }"), tmp)
            assertTrue(st.tls); assertFalse(st.certificateGenerated)
            assertEquals(cert(certPem), cert(st.certificatePem!!))
            assertEquals("a", get(trusting(cert(certPem)), st.baseUrl + "/a").body())
        }
    }

    @Test fun badTlsConfigurationFailsWithAReadableMessage() {
        MockManager(watchFiles = false).use { m ->
            val e = assertFailsWith<MockStartException> { m.start(yaml("name: bad\ntls: { cert: nope.pem, key: nope.key }\nroutes:\n  - match: { path: /a }\n    response: { body: a }"), tmp) }
            assertTrue("tls.cert not found" in e.message!!, e.message)
            val e2 = assertFailsWith<MockStartException> { m.start(yaml("name: bad2\ntls: { cert: only.pem }\nroutes:\n  - match: { path: /a }\n    response: { body: a }"), tmp) }
            assertTrue("both 'cert' and 'key'" in e2.message!!, e2.message)
            Files.writeString(tmp.resolve("c.pem"), MockTls.selfSigned(listOf("localhost")).certificatePem)
            Files.writeString(tmp.resolve("k.pem"), "-----BEGIN RSA PRIVATE KEY-----\nAAAA\n-----END RSA PRIVATE KEY-----\n")
            val e3 = assertFailsWith<MockStartException> { m.start(yaml("name: bad3\ntls: { cert: c.pem, key: k.pem }\nroutes:\n  - match: { path: /a }\n    response: { body: a }"), tmp) }
            assertTrue("PKCS#8" in e3.message!!, e3.message)
        }
    }

    @Test fun disabledTlsBlockServesPlainHttp() {
        MockManager(watchFiles = false).use { m ->
            val st = m.start(yaml("name: off\ntls: { enabled: false }\nroutes:\n  - match: { path: /a }\n    response: { body: a }"), tmp)
            assertFalse(st.tls)
            assertEquals("a", Client(st.baseUrl!!).get("/a").body())
        }
    }

    // ---- examples ----

    @Test fun pathOfStripsBaseUrlAndTurnsParametersIntoPatterns() {
        assertEquals("/pets", ExampleMocks.pathOf("{{baseUrl}}/pets?limit=3"))
        assertEquals("/pets/{petId}", ExampleMocks.pathOf("{{baseUrl}}/pets/:petId"))
        assertEquals("/pets/{id}/photo", ExampleMocks.pathOf("https://api.test:8443/pets/{{id}}/photo#x"))
        assertEquals("/pets/{id}", ExampleMocks.pathOf("http://{{host}}/pets/{id}"))
        assertEquals("/", ExampleMocks.pathOf("https://api.test"))
        assertEquals("/a/*", ExampleMocks.pathOf("/a/v{{n}}"))
        assertEquals("/a/{id}/*", ExampleMocks.pathOf("/a/:id/:id"))
        assertEquals("/pets", ExampleMocks.pathOf("{{ base }}/pets/"))
    }

    private val sources = listOf(
        ExampleSource("pets/Get pet", "GET", "{{baseUrl}}/pets/:id", listOf(
            ExampleResponse("ok", 200, listOf("Content-Type" to "application/json", "Content-Length" to "999"), """{"id":7,"t":"{{request.path.id}}"}"""),
            ExampleResponse("missing", 404, listOf("Content-Type" to "application/json"), """{"error":"no pet"}"""),
        )),
        ExampleSource("pets/Mine", "GET", "{{baseUrl}}/pets/mine", listOf(ExampleResponse("mine", 200, emptyList(), "mine"))),
        ExampleSource("pets/Create", "post", "{{baseUrl}}/pets", listOf(ExampleResponse("created", 201, listOf("Location" to "/pets/8"), ""))),
        ExampleSource("pets/No examples", "GET", "{{baseUrl}}/none", emptyList()),
        ExampleSource("pets/Duplicate", "GET", "{{baseUrl}}/pets/{petId}", listOf(ExampleResponse("x", 200))),
    )

    @Test fun examplesBecomeRoutesWithSelectableResponses() {
        val r = ExampleMocks.build("Pet Store", sources)
        assertEquals("Pet-Store", r.def.name)
        assertEquals(2, r.skipped.size, r.skipped.toString())
        assertTrue(r.skipped.any { "no saved examples" in it } && r.skipped.any { "already served" in it })
        assertEquals(emptyList(), MockLoader.validate(r.def))
        withMock(r.def) { c, _ ->
            val ok = c.get("/pets/7")
            assertEquals(200, ok.statusCode())
            // served verbatim: no templating, no stale Content-Length
            assertEquals("""{"id":7,"t":"{{request.path.id}}"}""", ok.body())
            assertEquals("application/json", ok.headers().firstValue("content-type").get())
            assertEquals(404, c.get("/pets/7", mapOf("X-Mock-Example" to "missing")).statusCode())
            assertEquals("""{"error":"no pet"}""", c.get("/pets/7", mapOf("X-Mock-Status" to "404")).body())
            assertEquals(404, c.get("/pets/7", mapOf("Prefer" to "code=404")).statusCode())
            assertEquals(404, c.get("/pets/7", mapOf("Prefer" to "example=missing")).statusCode())
            assertEquals(200, c.get("/pets/7", mapOf("Prefer" to "example=ok")).statusCode())
            // literal path wins over the parameterized one, whatever the order
            assertEquals("mine", c.get("/pets/mine").body())
            val created = c.post("/pets", "{}")
            assertEquals(201, created.statusCode()); assertEquals("/pets/8", created.headers().firstValue("location").get())
            assertEquals(404, c.get("/none").statusCode())
        }
    }

    @Test fun generatedMockRoundTripsThroughYaml() {
        val def = ExampleMocks.build("api", sources, tls = MockTlsDef()).def
        val text = ExampleMocks.toYaml(def)
        assertEquals(def, MockLoader.parse(text, "generated.mock.yaml"))
        assertEquals(text, ExampleMocks.toYaml(MockLoader.parse(text)), "generation must be deterministic")
    }
}
