package lh.runner

import com.sun.net.httpserver.HttpsConfigurator
import com.sun.net.httpserver.HttpsServer
import kotlinx.coroutines.runBlocking
import lh.exec.ExecEvent
import lh.exec.TlsFailureReason
import lh.http.HttpEngineConfig
import lh.model.AuthSpec
import lh.model.HttpOptions
import lh.model.HttpSpec
import lh.model.TlsConfig
import lh.model.TlsPolicy
import lh.report.RunReport
import lh.storage.CollectionConfig
import lh.storage.FolderMeta
import lh.storage.TlsTarget
import lh.storage.TlsTrustStore
import lh.tls.TlsLayer
import okhttp3.tls.HandshakeCertificates
import okhttp3.tls.HeldCertificate
import org.junit.jupiter.api.io.TempDir
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** FR-TLS-02/04/07: the runner resolves one trust policy per request from the layers and hands it to the engine. */
class TlsRunTest {
    @TempDir lateinit var tmp: Path
    private val cert = HeldCertificate.Builder().commonName("dev.internal").addSubjectAlternativeName("127.0.0.1").build()

    private class Https(cert: HeldCertificate) : AutoCloseable {
        val paths = CopyOnWriteArrayList<String>()
        val auth = CopyOnWriteArrayList<String>()
        private val server = HttpsServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0).also { s ->
            s.httpsConfigurator = HttpsConfigurator(HandshakeCertificates.Builder().heldCertificate(cert).build().sslContext())
            s.createContext("/") { ex ->
                ex.use {
                    it.requestBody.readAllBytes()
                    paths += it.requestURI.path
                    it.requestHeaders.getFirst("Authorization")?.let { a -> auth += a }
                    val bytes = (if (it.requestURI.path == "/token") """{"access_token":"tok","token_type":"Bearer","expires_in":600}""" else "{}").toByteArray()
                    it.responseHeaders.add("Content-Type", "application/json")
                    it.sendResponseHeaders(200, bytes.size.toLong())
                    it.responseBody.use { o -> o.write(bytes) }
                }
            }
            s.start()
        }
        val base get() = "https://127.0.0.1:${server.address.port}"
        override fun close() = server.stop(0)
    }

    private fun run(col: lh.storage.LoadedCollection, options: RunOptions = RunOptions(), events: MutableList<ExecEvent>? = null, runner: Runner = Runner(Engines.default(HttpEngineConfig(cookieStore = null)))): RunReport =
        runBlocking { runner.run(Planner.plan(col), null, options) { e -> if (e is RunEvent.Exec) events?.add(e.event) } }

    @Test fun `untrusted server fails with the chain and one line saying what to do`() {
        Https(cert).use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/a")))
            val events = ArrayList<ExecEvent>()
            val item = run(col, events = events).items.single()
            assertTrue(item.error!!.contains("self-signed") && item.error!!.contains("lh tls trust 127.0.0.1:") && !item.error!!.contains('\n'), item.error)
            assertFalse(item.tlsVerifyDisabled)
            val failed = events.filterIsInstance<ExecEvent.Failed>().single()
            assertEquals(TlsFailureReason.SELF_SIGNED, failed.tls?.reason)
            assertEquals(lh.tls.CertUtil.sha256(cert.certificate), failed.tls!!.chain.single().sha256)
            assertTrue(srv.paths.isEmpty())
        }
    }

    @Test fun `trusting the failed certificate in the collection makes the next run pass`() {
        Https(cert).use { srv ->
            val dir = tmp.resolve("c")
            buildCollection(dir, CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/a")), folders = mapOf("f" to (FolderMeta() to listOf(get("02", "/b")))))
            val repo = lh.storage.CollectionRepository()
            val events = ArrayList<ExecEvent>()
            assertFalse(run(repo.load(dir), events = events).passed)
            val failure = events.filterIsInstance<ExecEvent.Failed>().first().tls!!
            TlsTrustStore(repo).add(failure.leaf!!.pem, TlsTarget.Collection(dir))
            val report = run(repo.load(dir))
            assertTrue(report.passed, report.items.mapNotNull { it.error }.toString())
            assertEquals(0, report.tlsVerifyDisabled)
            assertEquals(listOf("/a", "/b"), srv.paths.sorted())
            // a server presenting another certificate is still refused
            Https(HeldCertificate.Builder().commonName("dev.internal").addSubjectAlternativeName("127.0.0.1").build()).use { other ->
                repo.saveConfig(dir, repo.load(dir).config.copy(baseUrl = other.base))
                assertFalse(run(repo.load(dir)).passed)
            }
        }
    }

    @Test fun `layers decide request over folder over collection over app`() {
        Https(cert).use { srv ->
            val strict = get("strict", "/strict", http = HttpSpec("GET", "/strict", options = HttpOptions(tls = TlsConfig(verify = true))))
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base),
                root = listOf(get("top", "/top")),
                folders = mapOf("open" to (FolderMeta(tls = TlsConfig(verify = false)) to listOf(get("in", "/in"), strict))))
            val report = run(col)
            val by = report.items.associateBy { it.name }
            assertNotNull(by.getValue("top").error)
            assertNull(by.getValue("in").error); assertTrue(by.getValue("in").tlsVerifyDisabled)
            assertNotNull(by.getValue("strict").error); assertFalse(by.getValue("strict").tlsVerifyDisabled)
            assertEquals(1, report.tlsVerifyDisabled)
            assertEquals("WARNING: TLS certificate verification was DISABLED for 1 request(s)", report.tlsWarning)

            // app settings are the outermost layer: they help `top`, the request's own setting still wins for `strict`
            val appOff = run(col, RunOptions(tlsApp = TlsLayer(TlsConfig(verify = false), null, "app settings"))).items.associateBy { it.name }
            assertNull(appOff.getValue("top").error); assertNotNull(appOff.getValue("strict").error)
            val pem = tmp.resolve("home/certs").also { Files.createDirectories(it) }.resolve("dev.pem").also { Files.writeString(it, cert.certificatePem()) }
            val appCert = run(col, RunOptions(tlsApp = TlsLayer(TlsConfig(trustedCerts = listOf("certs/dev.pem")), pem.parent.parent, "app settings")))
            assertTrue(appCert.passed, appCert.items.mapNotNull { it.error }.toString())
            assertEquals(1, appCert.tlsVerifyDisabled, "only the folder that switched verification off")

            // command line overrides are innermost
            val insecure = run(col, RunOptions(tlsOverride = TlsConfig(verify = false)))
            assertTrue(insecure.passed); assertEquals(3, insecure.tlsVerifyDisabled)
            val cacert = run(col, RunOptions(tlsOverride = TlsConfig(trustedCerts = listOf(pem.toString()))))
            assertTrue(cacert.passed)
        }
    }

    @Test fun `unreadable certificate file is a clear request error`() {
        Https(cert).use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, tls = TlsConfig(trustedCerts = listOf("certs/missing.pem"))), root = listOf(get("01", "/a")))
            val error = run(col).items.single().error
            assertTrue(error != null && error.contains("missing.pem"), error)
        }
    }

    @Test fun `oauth token calls follow the same policy`() {
        Https(cert).use { srv ->
            val cfg = mapOf("grant_type" to "client_credentials", "access_token_url" to "${srv.base}/token", "client_id" to "cid", "client_secret" to "sec")
            val pem = tmp.resolve("dev.pem").also { Files.writeString(it, cert.certificatePem()) }
            fun runWith(policy: TlsPolicy): RunReport {
                val engines = Engines.default(HttpEngineConfig(cookieStore = null, trust = policy))
                val oauth = OAuthRuntime(EngineTokenHttp(engines.getValue("http"), tls = policy), "c")
                val col = buildCollection(tmp.resolve("c-${System.nanoTime()}"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.OAuth2(cfg)), root = listOf(get("01", "/echo")))
                return run(col, RunOptions(tlsOverride = TlsConfig(verify = policy.verify, trustedCerts = policy.trustedCerts)), runner = Runner(engines, auth = AuthApplier(oauth)))
            }
            val refused = runWith(TlsPolicy.DEFAULT).items.single()
            assertTrue(refused.error!!.contains("lh tls trust 127.0.0.1:"), refused.error)
            assertTrue(srv.paths.isEmpty())
            val ok = runWith(TlsPolicy(trustedCerts = listOf(pem.toString())))
            assertTrue(ok.passed, ok.items.mapNotNull { it.error }.toString())
            assertEquals(listOf("/token", "/echo"), srv.paths.toList())
            assertTrue(srv.auth.contains("Bearer tok"))
        }
    }

    // ---- items 3 and 5: the policy of the request being run reaches OAuth and script calls; trust failures stay structured ----

    @Test fun `oauth token calls use the full policy of the request, folder included`() {
        Https(cert).use { srv ->
            val cfg = mapOf("grant_type" to "client_credentials", "access_token_url" to "${srv.base}/token", "client_id" to "cid", "client_secret" to "sec")
            fun runOf(req: lh.model.Request, folder: String?, events: MutableList<ExecEvent>? = null): lh.report.ItemResult {
                val engines = Engines.default(HttpEngineConfig(cookieStore = null))
                // the token client itself is strict (default policy): only the policy of the request being run can let it through
                val oauth = OAuthRuntime(EngineTokenHttp(engines.getValue("http")), "c")
                val config = CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.OAuth2(cfg))
                val col = if (folder == null) buildCollection(tmp.resolve("c-${System.nanoTime()}"), config, root = listOf(req))
                    else buildCollection(tmp.resolve("c-${System.nanoTime()}"), config, folders = mapOf(folder to (FolderMeta(tls = TlsConfig(verify = false)) to listOf(req))))
                return run(col, events = events, runner = Runner(engines, auth = AuthApplier(oauth))).items.single()
            }
            val inside = runOf(get("in", "/in"), "open")
            assertNull(inside.error, "the folder's verify:false reaches the token call")
            assertTrue(srv.auth.contains("Bearer tok"))
            // the request outside the folder fails on trust while fetching the token; the failure stays structured on the event
            srv.paths.clear()
            val events = ArrayList<ExecEvent>()
            val strict = runOf(get("strict", "/strict"), null, events)
            assertTrue(strict.error!!.startsWith("auth failed:"), strict.error)
            assertTrue(srv.paths.isEmpty())
            val failed = events.filterIsInstance<ExecEvent.Failed>().single()
            assertEquals(TlsFailureReason.SELF_SIGNED, failed.tls?.reason)
            assertEquals(lh.tls.CertUtil.sha256(cert.certificate), failed.tls!!.chain.single().sha256)
        }
    }

    @Test fun `oauth discovery and tokens trust a certificate listed by the request layer`() {
        Https(cert).use { srv ->
            val pem = tmp.resolve("dev.pem").also { Files.writeString(it, cert.certificatePem()) }
            val cfg = mapOf("grant_type" to "client_credentials", "access_token_url" to "${srv.base}/token", "client_id" to "cid", "client_secret" to "sec")
            val engines = Engines.default(HttpEngineConfig(cookieStore = null))
            val oauth = OAuthRuntime(EngineTokenHttp(engines.getValue("http")), "c")
            val own = get("own", "/own", http = HttpSpec("GET", "/own", options = HttpOptions(tls = TlsConfig(trustedCerts = listOf(pem.toString())))))
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.OAuth2(cfg)), root = listOf(own))
            val report = run(col, runner = Runner(engines, auth = AuthApplier(oauth)))
            assertTrue(report.passed, report.items.mapNotNull { it.error }.toString())
        }
    }

    @Test fun `requests sent by scripts get the policy of the request being run`() {
        Https(cert).use { srv ->
            val pem = tmp.resolve("dev.pem").also { Files.writeString(it, cert.certificatePem()) }
            val hooks = FakeHooks { ScriptOutcome.EMPTY }
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base),
                root = listOf(get("plain", "/p", scripts = lh.model.Scripts(pre = "x"))),
                folders = mapOf("open" to (FolderMeta(tls = TlsConfig(verify = false, trustedCerts = listOf(pem.toString()))) to listOf(get("in", "/in", scripts = lh.model.Scripts(pre = "x"))))))
            run(col, RunOptions(scriptsTrusted = true), runner = Runner(Engines.default(HttpEngineConfig(cookieStore = null)), hooks = hooks))
            val byName = hooks.calls.associateBy { it.requestName }
            assertTrue(byName.getValue("plain").tls!!.verify)
            val inside = byName.getValue("in").tls!!
            assertFalse(inside.verify); assertEquals(listOf(pem.toString()), inside.trustedCerts)
        }
    }

    @Test fun `the script http bridge judges certificates by the policy it is given`() {
        Https(cert).use { srv ->
            val pem = tmp.resolve("dev.pem").also { Files.writeString(it, cert.certificatePem()) }
            val engine = Engines.default(HttpEngineConfig(cookieStore = null)).getValue("http")
            val bridge = EngineHttpBridge(engine)
            fun call(b: lh.script.api.HttpBridge) = runBlocking { b.send(lh.script.api.BridgeRequest("${srv.base}/x", "GET", emptyList(), null)) }
            val refused = runCatching { call(bridge) }.exceptionOrNull()
            assertNotNull(refused, "strict by default")
            assertEquals(200, call(bridge.withPolicy(TlsPolicy(trustedCerts = listOf(pem.toString())))).status)
            assertEquals(200, call(bridge.withPolicy(TlsPolicy(verify = false))).status)
        }
    }
}
