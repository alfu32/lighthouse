package lh.cli

import lh.idp.MockIdp
import lh.model.Assertion
import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.Request
import lh.storage.CollectionConfig
import lh.storage.CollectionRepository
import lh.storage.FolderMeta
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread
import kotlin.io.path.readText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** `lh mock idp` and `lh run --with-idp`: the mock OAuth/OIDC provider from the command line. */
class IdpCliTest {
    @TempDir lateinit var tmp: Path

    private fun idpConfig(autoApprove: Boolean = true): Path = tmp.resolve("idp.yaml").also {
        Files.writeString(it, """
            autoApprove: $autoApprove
            autoApproveUser: alice
            clients:
              - id: svc
                secret: svc-secret
              - id: app
                redirectUris: [ "http://127.0.0.1/callback" ]
            users:
              - username: alice
                password: wonderland
                claims: { email: alice@example.test }
        """.trimIndent())
    }

    private fun stream() = ByteArrayOutputStream().let { it to PrintStream(it, true) }

    @Test fun mockIdpServesPrintsEndpointsLogsRequestsAndStops() {
        val (outBytes, out) = stream(); val (errBytes, err) = stream()
        val stop = CountDownLatch(1); val up = CountDownLatch(1)
        val idpRef = AtomicReference<MockIdp>()
        var code = -1
        val t = thread { code = IdpService.serve(idpConfig(), null, "idp", out, err, stop, started = { idpRef.set(it); up.countDown() }) }
        try {
            assertTrue(up.await(20, TimeUnit.SECONDS), "IdP did not start: $errBytes")
            val idp = idpRef.get()
            val banner = errBytes.toString()
            assertTrue("mock IdP serving at http://127.0.0.1:${idp.port}" in banner, banner)
            for (label in listOf("issuer", "discovery", "authorization", "token", "userinfo", "jwks", "device authorization")) assertTrue(label in banner, "missing $label in\n$banner")
            assertTrue("auto-approve: on (user: alice)" in banner, banner)
            assertTrue("clients: svc, app" in banner && "users:   alice" in banner, banner)
            assertFalse("svc-secret" in banner || "wonderland" in banner, "credentials must not be printed")

            val http = HttpClient.newHttpClient()
            val disco = http.send(HttpRequest.newBuilder(URI(idp.endpoints.discovery)).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, disco.statusCode())
            assertTrue("\"token_endpoint\"" in disco.body())
            val deadline = System.nanoTime() + 10_000_000_000
            while ("-> 200" !in outBytes.toString() && System.nanoTime() < deadline) Thread.sleep(20)
            assertTrue(Regex("""GET \S*openid-configuration -> 200""").containsMatchIn(outBytes.toString()), outBytes.toString())
        } finally {
            stop.countDown()
            t.join(10_000)
        }
        assertFalse(t.isAlive, "serve must return after the stop signal")
        assertEquals(0, code)
    }

    @Test fun detachedIdpIsManagedByTheMockRegistry() {
        val reg = MockRegistry(tmp.resolve("home"))
        val (o, out) = stream()
        IdpService.start(idpConfig(), null, "idp-bg", out, reg)
        try {
            val entry = reg.live().singleOrNull { it.name == "idp-bg" } ?: kotlin.test.fail("not registered: $o")
            assertTrue("mock IdP 'idp-bg' started" in o.toString() && entry.baseUrl in o.toString(), o.toString())
            val disco = HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI("${entry.baseUrl}/.well-known/openid-configuration")).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, disco.statusCode())
            val (s, sOut) = stream(); MockService.status(sOut, reg)
            assertTrue("idp-bg" in s.toString(), s.toString())
            kotlin.test.assertFailsWith<ConfigError> { IdpService.start(idpConfig(), null, "idp-bg", out, reg) }
        } finally {
            val (_, sOut) = stream()
            val entry = reg.get("idp-bg")
            MockService.stop(listOf("idp-bg"), false, sOut, reg)
            if (entry != null) {
                assertTrue(ProcessHandle.of(entry.pid).map { !it.isAlive }.orElse(true), "the IdP process must be gone after stop")
                // Windows releases a terminated process's file handles a moment after it exits; @TempDir cleanup must not race that.
                val end = System.nanoTime() + 15_000_000_000
                while (runCatching { java.nio.file.Files.deleteIfExists(java.nio.file.Path.of(entry.log)) }.isFailure && System.nanoTime() < end) Thread.sleep(50)
            }
        }
        val deadline = System.nanoTime() + 15_000_000_000
        while (reg.live().isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(50)
        assertTrue(reg.live().isEmpty(), "the detached IdP must be gone after stop")
    }

    @Test fun badIdpConfigIsAConfigError() {
        val bad = tmp.resolve("bad.yaml").also { Files.writeString(it, "clients: 12\n") }
        val r = captureCli("mock", "idp", "--config", bad.toString())
        assertEquals(ExitCodes.CONFIG, r.code, r.all)
        assertTrue("cannot read IdP config" in r.err, r.err)
        val missing = captureCli("run", tmp.resolve("nope").toString(), "--with-idp", tmp.resolve("missing.yaml").toString())
        assertEquals(ExitCodes.RUNTIME_OR_USAGE, missing.code, missing.all)
    }

    private fun oauthCollection(api: String): Path {
        val root = tmp.resolve("col")
        val repo = CollectionRepository()
        repo.create(root, "idp-e2e")
        repo.saveConfig(root, CollectionConfig(name = "idp-e2e"))
        // machine to machine: client credentials, endpoints from the variables --with-idp provides
        repo.createFolder(root, "machine", FolderMeta(name = "machine", auth = AuthSpec.OAuth2(mapOf(
            "grant_type" to "client_credentials", "token_url" to "{{idp.token_url}}", "client_id" to "svc", "client_secret" to "svc-secret", "scope" to "orders:read",
        ))))
        repo.createRequest(root, "machine", Request(name = "Call API", http = HttpSpec("GET", "$api/orders"), assertions = listOf(
            Assertion("status", op = "eq", value = "200"), Assertion("jsonpath", path = "$.auth", op = "matches", value = "^Bearer [A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+\\.[A-Za-z0-9_-]+$"),
        )))
        repo.createRequest(root, "machine", Request(name = "Introspect by discovery", http = HttpSpec("GET", "{{idp.discovery_url}}"), auth = AuthSpec.NoAuth, assertions = listOf(
            Assertion("status", op = "eq", value = "200"), Assertion("jsonpath", path = "$.issuer", op = "matches", value = "^https?://127\\.0\\.0\\.1:\\d+$"),
        )))
        // a person: authorization code + PKCE through OIDC discovery; the mock IdP approves as alice
        repo.createFolder(root, "person", FolderMeta(name = "person", auth = AuthSpec.OAuth2(mapOf(
            "grant_type" to "authorization_code", "issuer" to "{{idp.issuer}}", "client_id" to "app", "pkce" to "true",
            "redirect_uri" to "http://127.0.0.1/callback", "scope" to "openid email",
        ))))
        // the IdP itself checks the token: userinfo answers 200 only for a token it issued to a user
        repo.createRequest(root, "person", Request(name = "Who am I", http = HttpSpec("GET", "{{idp.userinfo_url}}"), assertions = listOf(
            Assertion("status", op = "eq", value = "200"), Assertion("jsonpath", path = "$.sub", op = "eq", value = "alice"),
            Assertion("jsonpath", path = "$.email", op = "eq", value = "alice@example.test"),
        )))
        return root
    }

    @Test fun runWithIdpAcquiresTokensByClientCredentialsAndAuthorizationCode() {
        RecordingServer().use { api ->
            val col = oauthCollection(api.base)
            val out = tmp.resolve("reports")
            val r = captureCli("run", col.toString(), "--with-idp", idpConfig().toString(), "--reporter", "json,tap", "--out", out.toString())
            assertEquals(0, r.code, r.all)
            assertTrue("mock IdP started at http://127.0.0.1:" in r.err, r.err)
            val tap = out.resolve("lh-report.tap").readText()
            assertTrue(tap.startsWith("TAP version 13\n1..7\n"), tap)
            assertFalse("not ok" in tap, tap)
            // the API saw a bearer token issued for the client; nothing secret in the report
            val seen = assertNotNull(api.seen.firstOrNull { it.path == "/orders" })
            assertTrue(seen.headers.getValue("authorization").startsWith("Bearer "), seen.headers.toString())
            val json = out.resolve("lh-report.json").readText()
            assertFalse("svc-secret" in json, "client secret leaked into the report")
        }
    }

    // ---- TLS (item 6): lh mock idp --tls [--tls-cert/--tls-key] [--export-cert], mirroring the mock server ----

    private fun trusting(pem: Path): HttpClient =
        HttpClient.newBuilder().sslContext(lh.tls.TlsTrust.cached(lh.model.TlsPolicy(trustedCerts = listOf(pem.toString()))).sslContext).build()

    @Test fun mockIdpServesHttpsWithAGeneratedCertificateAndExportsIt() {
        val (_, out) = stream(); val (errBytes, err) = stream()
        val stop = CountDownLatch(1); val up = CountDownLatch(1)
        val idpRef = AtomicReference<MockIdp>()
        val exported = tmp.resolve("out/idp.pem")
        val t = thread { IdpService.serve(idpConfig(), null, "idp", out, err, stop, started = { idpRef.set(it); up.countDown() }, tlsOptions = IdpTlsOptions(tls = true, exportCert = exported)) }
        try {
            assertTrue(up.await(20, TimeUnit.SECONDS), "IdP did not start: $errBytes")
            val idp = idpRef.get()
            assertTrue(idp.baseUrl.startsWith("https://127.0.0.1:"), idp.baseUrl)
            assertTrue(idp.endpoints.issuer.startsWith("https://") && idp.endpoints.token.startsWith("https://"), idp.endpoints.toString())
            val banner = errBytes.toString()
            assertTrue("TLS: HTTPS, certificate SHA-256" in banner && "self-signed certificate generated" in banner && "certificate written to $exported" in banner, banner)
            assertTrue(Files.readString(exported).startsWith("-----BEGIN CERTIFICATE-----"))
            val disco = trusting(exported).send(HttpRequest.newBuilder(URI(idp.endpoints.discovery)).build(), HttpResponse.BodyHandlers.ofString())
            assertEquals(200, disco.statusCode())
            assertTrue(disco.body().contains("\"issuer\":\"https://") || disco.body().contains("\"issuer\": \"https://"), disco.body())
            // without the exported certificate the handshake is refused
            kotlin.test.assertFailsWith<javax.net.ssl.SSLException> { HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI(idp.endpoints.discovery)).build(), HttpResponse.BodyHandlers.ofString()) }
        } finally { stop.countDown(); t.join(10_000) }
    }

    @Test fun exportCertNeedsAnHttpsIdp() {
        val r = captureCli("mock", "idp", "--config", idpConfig().toString(), "--export-cert", tmp.resolve("x.pem").toString())
        assertEquals(ExitCodes.CONFIG, r.code, r.all)
        assertTrue("--export-cert needs an HTTPS IdP" in r.err, r.err)
        val half = captureCli("mock", "idp", "--tls-cert", idpConfig().toString())
        assertEquals(ExitCodes.CONFIG, half.code, half.all)
        assertTrue("--tls-cert and --tls-key go together" in half.err, half.err)
    }

    @Test fun runWithIdpOverHttpsTrustingTheExportedCertificate() {
        // the certificate the IdP serves is one we hold (cert + key files); the run trusts the certificate file with --cacert
        val (certPem, keyPem) = lh.mock.MockTls.selfSignedPem(listOf("127.0.0.1", "localhost"), "Lighthouse test IdP")
        val certFile = tmp.resolve("idp-cert.pem").also { Files.writeString(it, certPem) }
        Files.writeString(tmp.resolve("idp-key.pem"), keyPem)
        val cfg = tmp.resolve("idp-tls.yaml").also { Files.writeString(it, Files.readString(idpConfig()) + "\ntls:\n  cert: idp-cert.pem\n  key: idp-key.pem\n") }
        RecordingServer().use { api ->
            val col = oauthCollection(api.base)
            val ok = captureCli("run", col.toString(), "--with-idp", cfg.toString(), "--cacert", certFile.toString(), "--reporter", "tap", "--out", tmp.resolve("reports").toString())
            assertEquals(0, ok.code, ok.all)
            assertTrue("mock IdP started at https://127.0.0.1:" in ok.err && "mock IdP serves HTTPS" in ok.err, ok.err)
            assertFalse("not ok" in tmp.resolve("reports/lh-report.tap").readText())
            assertTrue(api.seen.any { it.path == "/orders" && it.headers.getValue("authorization").startsWith("Bearer ") })

            // without trusting the certificate the token call fails on trust, with the fix in one line
            api.seen.clear()
            val refused = captureCli("run", col.toString(), "--with-idp", cfg.toString())
            assertEquals(1, refused.code.coerceAtMost(1), refused.all)
            assertTrue("self-signed" in refused.out + refused.err && "lh tls trust 127.0.0.1:" in refused.out + refused.err, refused.all)
            assertTrue(api.seen.none { it.path == "/orders" })
        }
    }
}
