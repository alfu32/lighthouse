package lh.cli

import lh.mock.MockStatus
import lh.model.Assertion
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.Example
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.security.KeyStore
import java.security.cert.CertificateFactory
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManagerFactory
import kotlin.concurrent.thread
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Mocks from saved examples / OpenAPI documents, and the HTTPS listener, through the CLI service. */
class MockSourcesCliTest {
    @TempDir lateinit var tmp: Path

    private fun collection(): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "Pets")
        repo.saveConfig(root, CollectionConfig(name = "Pets", baseUrl = "https://api.pets.test/v1"))
        val get = repo.createRequest(root, "", Request(name = "Get pet", http = HttpSpec("GET", "/pets/:id")))
        repo.saveExamples(root, get.path, listOf(
            Example("found", 200, listOf(KeyValue("X-Source", "example")), """{"id":7,"name":"Rex"}""", contentType = "application/json"),
            Example("missing", 404, emptyList(), """{"error":"no such pet"}""", contentType = "application/json"),
        ))
        repo.createRequest(root, "", Request(name = "No example", http = HttpSpec("GET", "/nothing")))
        return root
    }

    private val openApi = """
        openapi: 3.0.3
        info: { title: Orders API, version: "1" }
        servers: [ { url: "https://orders.test/api" } ]
        paths:
          /orders/{id}:
            get:
              summary: Get order
              parameters: [ { name: id, in: path, required: true, schema: { type: string } } ]
              responses:
                "200":
                  description: The order
                  content:
                    application/json:
                      schema:
                        type: object
                        properties:
                          id: { type: string, example: o-1 }
                          total: { type: number, example: 12.5 }
                          paid: { type: boolean }
                "404":
                  description: Not found
                  content: { application/json: { example: { error: unknown order } } }
    """.trimIndent()

    private class Running(val status: MockStatus, val out: ByteArrayOutputStream, val err: ByteArrayOutputStream, private val stop: CountDownLatch, private val t: Thread, private val code: () -> Int) : AutoCloseable {
        override fun close() { stop.countDown(); t.join(10_000); assertFalse(t.isAlive); assertEquals(0, code()) }
    }

    private fun serve(source: Path, options: MockRunOptions): Running {
        val out = ByteArrayOutputStream(); val err = ByteArrayOutputStream()
        val stop = CountDownLatch(1); val up = CountDownLatch(1)
        val st = AtomicReference<MockStatus>(); val failure = AtomicReference<Throwable>()
        var code = -1
        val t = thread {
            try { code = MockService.serve(source, PrintStream(out, true), PrintStream(err, true), stop, watch = false, options = options, started = { st.set(it); up.countDown() }) }
            catch (e: Throwable) { failure.set(e); up.countDown() }
        }
        assertTrue(up.await(20, TimeUnit.SECONDS), "mock did not start: $err")
        failure.get()?.let { throw it }
        return Running(st.get(), out, err, stop, t) { code }
    }

    private val plain = HttpClient.newHttpClient()
    private fun get(c: HttpClient, url: String, vararg headers: Pair<String, String>): HttpResponse<String> {
        val b = HttpRequest.newBuilder(URI(url)); headers.forEach { b.header(it.first, it.second) }
        return c.send(b.build(), HttpResponse.BodyHandlers.ofString())
    }

    @Test fun collectionExamplesAreServed() {
        serve(collection(), MockRunOptions(fromExamples = true)).use { m ->
            val base = m.status.baseUrl!!
            assertEquals("Pets", m.status.name)
            val ok = get(plain, "$base/v1/pets/7")
            assertEquals(200, ok.statusCode()); assertEquals("""{"id":7,"name":"Rex"}""", ok.body())
            assertEquals("application/json", ok.headers().firstValue("content-type").get())
            assertEquals("example", ok.headers().firstValue("x-source").get())
            assertEquals(404, get(plain, "$base/v1/pets/7", "X-Mock-Example" to "missing").statusCode())
            assertEquals(404, get(plain, "$base/v1/nothing").statusCode())
            assertTrue("no-example: no saved examples" in m.err.toString(), m.err.toString())
        }
    }

    @Test fun openApiDocumentIsServedFromItsDocumentedResponses() {
        val api = tmp.resolve("orders.yaml").also { Files.writeString(it, openApi) }
        serve(api, MockRunOptions(fromExamples = true, name = "orders")).use { m ->
            assertEquals("orders", m.status.name)
            val base = m.status.baseUrl!!
            val ok = get(plain, "$base/orders/o-1")
            assertEquals(200, ok.statusCode())
            val body = ok.body().replace(Regex("\\s"), "")
            assertEquals("""{"id":"o-1","total":12.5,"paid":false}""", body)
            val nf = get(plain, "$base/orders/x", "Prefer" to "code=404")
            assertEquals(404, nf.statusCode()); assertTrue("unknown order" in nf.body())
        }
    }

    @Test fun mockGenerateWritesAMockFileThatRunsUnchanged() {
        val col = collection()
        val file = tmp.resolve("gen/pets.mock.yaml")
        val r = captureCli("mock", "generate", col.toString(), "-o", file.toString())
        assertEquals(0, r.code, r.all)
        assertTrue("name: Pets" in file.readText() || "name: \"Pets\"" in file.readText(), file.readText())
        assertEquals(file.readText(), captureCli("mock", "generate", col.toString()).out, "stdout and file output must be the same, and deterministic")
        serve(file, MockRunOptions()).use { m -> assertEquals(200, get(plain, m.status.baseUrl + "/v1/pets/1").statusCode()) }
    }

    @Test fun tlsOverrideServesHttpsAndExportsTheCertificate() {
        val file = tmp.resolve("api.mock.yaml").also { Files.writeString(it, "name: api\nroutes:\n  - match: { path: /hello }\n    response: { body: hi }\n") }
        val pem = tmp.resolve("out/mock.pem")
        serve(file, MockRunOptions(tls = true, exportCert = pem)).use { m ->
            val base = m.status.baseUrl!!
            assertTrue(base.startsWith("https://127.0.0.1:"), base)
            assertTrue("serving 1 route(s) at https://" in m.err.toString() && "self-signed certificate generated" in m.err.toString(), m.err.toString())
            val cert = Files.newInputStream(pem).use { CertificateFactory.getInstance("X.509").generateCertificate(it) }
            val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply { load(null, null); setCertificateEntry("mock", cert) }
            val ctx = SSLContext.getInstance("TLS").apply { init(null, TrustManagerFactory.getInstance(TrustManagerFactory.getDefaultAlgorithm()).apply { init(ks) }.trustManagers, null) }
            assertEquals("hi", get(HttpClient.newBuilder().sslContext(ctx).build(), "$base/hello").body())
        }
    }

    @Test fun lhRunCallsAnHttpsMockOnlyWhenTrustIsRelaxed() {
        val file = tmp.resolve("sec.mock.yaml").also { Files.writeString(it, "name: sec\ntls: {}\nroutes:\n  - match: { path: /hello }\n    response: { body: hi }\n") }
        val root = tmp.resolve("runcol")
        val repo = CollectionRepository()
        repo.create(root, "tls")
        repo.saveConfig(root, CollectionConfig(name = "tls"))
        repo.createRequest(root, "", Request(name = "hello", http = HttpSpec("GET", "{{mockUrl}}/hello"), assertions = listOf(Assertion("status", op = "eq", value = "200"), Assertion("body", op = "eq", value = "hi"))))
        val strict = captureCli("run", root.toString(), "--with-mock", file.toString())
        assertEquals(1, strict.code, strict.all)
        val relaxed = captureCli("run", root.toString(), "--with-mock", file.toString(), "--insecure")
        assertEquals(0, relaxed.code, relaxed.all)
    }

    @Test fun misuseIsReportedAsConfigError() {
        val col = collection()
        val noFlag = captureCli("mock", "run", col.toString())
        assertEquals(ExitCodes.CONFIG, noFlag.code, noFlag.all)
        assertTrue("--from-examples" in noFlag.err, noFlag.err)
        val file = tmp.resolve("p.mock.yaml").also { Files.writeString(it, "name: p\nroutes:\n  - match: { path: /a }\n    response: { body: a }\n") }
        val half = captureCli("mock", "run", file.toString(), "--tls-cert", file.toString())
        assertEquals(ExitCodes.CONFIG, half.code, half.all)
        assertTrue("--tls-cert and --tls-key go together" in half.err, half.err)
        val empty = tmp.resolve("empty").also { CollectionRepository().create(it, "empty") }
        val none = captureCli("mock", "run", empty.toString(), "--from-examples")
        assertEquals(ExitCodes.CONFIG, none.code, none.all)
        assertTrue("no saved examples" in none.err, none.err)
        val junk = tmp.resolve("junk.txt").also { Files.writeString(it, "hello") }
        assertEquals(ExitCodes.CONFIG, captureCli("mock", "generate", junk.toString()).code)
    }
}
