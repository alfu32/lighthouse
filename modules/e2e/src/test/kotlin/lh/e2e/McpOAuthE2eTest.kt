package lh.e2e

import com.nimbusds.jwt.SignedJWT
import kotlinx.coroutines.runBlocking
import lh.auth.BrowserLauncher
import lh.auth.InMemoryTokenStore
import lh.idp.GrantType
import lh.idp.IdpClient
import lh.idp.IdpConfig
import lh.idp.IdpUser
import lh.idp.MockIdp
import lh.mcp.fake.FakeMcpServer
import lh.runner.AuthApplier
import lh.runner.Engines
import lh.runner.EngineTokenHttp
import lh.runner.OAuthRuntime
import lh.runner.Planner
import lh.runner.RunOptions
import lh.runner.Runner
import lh.storage.CollectionRepository
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * MCP servers that answer 401: Lighthouse discovers the authorization server, gets a token from the (mock) IdP with the
 * `resource` parameter and retries once. In-process servers on 127.0.0.1 only.
 */
class McpOAuthE2eTest {
    @TempDir lateinit var tmp: Path

    @BeforeEach fun natives() { assumeTrue(lh.script.quickjs.QuickJsScriptEngine.isAvailable(), "libqjs not bundled for this platform") }

    private fun collection(oauth: String): Fixture = Fixture(tmp.resolve("col")).apply {
        write("lighthouse.yaml", "format: 1\nname: mcp-oauth\n")
        write("environments/local.env.yaml", "name: local\n")
    }

    private fun audOf(token: String): List<String> = SignedJWT.parse(token).jwtClaimsSet.audience

    private fun serverFor(idp: MockIdp): FakeMcpServer = FakeMcpServer().also { mcp ->
        mcp.authorizationServer = idp.baseUrl
        mcp.tokenValidator = { t -> runCatching { audOf(t) }.getOrDefault(emptyList()).contains(mcp.url) }
    }

    @Test fun clientCredentialsInLhRun() {
        MockIdp.start(IdpConfig(clients = listOf(IdpClient("mcp-cc", secret = "s3cret", grantTypes = listOf(GrantType.CLIENT_CREDENTIALS), scopes = listOf("mcp:tools"))))).use { idp ->
            serverFor(idp).use { mcp ->
                val fx = collection("")
                fx.write("tools.req.yaml", """
                    format: 1
                    name: List tools
                    protocol: mcp
                    mcp:
                      url: "${mcp.url}"
                      operation: tools/list
                      oauth:
                        clientId: mcp-cc
                        clientSecret: s3cret
                    assertions:
                      - type: status
                        op: eq
                        value: "200"
                """)
                fx.write("tools2.req.yaml", """
                    format: 1
                    name: List tools again
                    protocol: mcp
                    mcp:
                      url: "${mcp.url}"
                      operation: ping
                      oauth:
                        clientId: mcp-cc
                        clientSecret: s3cret
                """)
                val run = fx.run("--trust", "-e", "local")
                assertEquals(0, run.code, run.cli.all)
                with(run) { assertTrue(item("List tools").passed()); assertTrue(item("List tools").logs().any { "retrying with the OAuth access token" in it }, item("List tools").logs().toString()) }
                // refused once for the whole run, then sent with a token whose audience is the MCP resource; later requests send it at once
                assertEquals(1, mcp.seen.count { it.path == "/mcp" && it.method == "POST" && it.headers["authorization"] == null && "initialize" in it.body })
                assertTrue(mcp.seen.any { it.headers["authorization"]?.startsWith("Bearer ") == true })
                // the second request reuses the cached token: one token request in total
                assertEquals(1, idp.requests.count { it.path.endsWith("/token") && it.status == 200 }, idp.requests.toString())
            }
        }
    }

    @Test fun headlessAuthorizationCodeWithoutAClientOrCachedTokenFailsWithAnExplanation() {
        MockIdp.start(IdpConfig(clients = listOf(IdpClient("c", secret = "s")))).use { idp ->
            serverFor(idp).use { mcp ->
                val fx = collection("")
                fx.write("tools.req.yaml", "format: 1\nname: Denied\nprotocol: mcp\nmcp:\n  url: \"${mcp.url}\"\n  operation: tools/list\n")
                val run = fx.run("--trust", "-e", "local")
                assertEquals(1, run.code, run.cli.all)
                with(run) {
                    val err = item("Denied").str("error")!!
                    assertTrue("automatic OAuth failed" in err && "cannot open a browser" in err && "mcp.oauth.clientId" in err, err)
                }
                // oauth.auto: false keeps the old behaviour, a discovery report
                fx.write("tools.req.yaml", "format: 1\nname: Denied\nprotocol: mcp\nmcp:\n  url: \"${mcp.url}\"\n  operation: tools/list\n  oauth:\n    auto: false\n")
                val off = fx.run("--trust", "-e", "local")
                with(off) { val err = item("Denied").str("error")!!; assertTrue("The server requires OAuth authorization" in err && "automatic" !in err, err) }
            }
        }
    }

    /** The interactive path (desktop): dynamic client registration, authorization code + PKCE in a "browser", resource parameter, one retry. */
    @Test fun interactiveAuthorizationCodeWithDynamicRegistration() {
        val idpConfig = IdpConfig(
            clients = listOf(IdpClient("dyn-client-1", redirectUris = listOf("http://127.0.0.1/callback"), grantTypes = listOf(GrantType.AUTHORIZATION_CODE, GrantType.REFRESH_TOKEN), scopes = listOf("mcp:tools"))),
            users = listOf(IdpUser("alice", password = "pw1")), autoApprove = true,
        )
        MockIdp.start(idpConfig).use { idp ->
            serverFor(idp).use { mcp ->
                // the mock IdP has no registration endpoint: a tiny metadata server announces the IdP's endpoints plus the fake's /register
                val meta = com.sun.net.httpserver.HttpServer.create(java.net.InetSocketAddress(java.net.InetAddress.getByName("127.0.0.1"), 0), 0)
                val metaBase = "http://127.0.0.1:${meta.address.port}"
                meta.createContext("/.well-known/oauth-authorization-server") { x ->
                    val e = idp.endpoints
                    val body = """{"issuer":"$metaBase","authorization_endpoint":"${e.authorization}","token_endpoint":"${e.token}","registration_endpoint":"${mcp.base}/register","code_challenge_methods_supported":["S256"]}""".toByteArray()
                    x.responseHeaders.add("Content-Type", "application/json"); x.sendResponseHeaders(200, body.size.toLong()); x.responseBody.use { it.write(body) }
                }
                meta.start()
                mcp.authorizationServer = metaBase
                try {
                val fx = collection("")
                fx.write("tools.req.yaml", "format: 1\nname: Browse\nprotocol: mcp\nmcp:\n  url: \"${mcp.url}\"\n  operation: tools/list\n")
                val browser = object : BrowserLauncher {
                    override fun open(url: String): Boolean {
                        Thread.ofVirtual().start {
                            runCatching { HttpClient.newBuilder().followRedirects(HttpClient.Redirect.ALWAYS).build().use { c -> c.send(HttpRequest.newBuilder(URI(url)).GET().build(), HttpResponse.BodyHandlers.discarding()) } }
                        }
                        return true
                    }
                }
                val engines = Engines.default()
                val store = InMemoryTokenStore()
                fun oauth() = OAuthRuntime(EngineTokenHttp(engines.getValue("http")), "mcp-oauth", store, browser)
                val loaded = CollectionRepository().load(fx.root)
                val report = runBlocking { Runner(engines, auth = AuthApplier(oauth())).run(Planner.plan(loaded), null, RunOptions(scriptsTrusted = true)) }
                val item = report.items.single()
                assertTrue(item.passed, item.toString())
                assertEquals(1, mcp.registrations.get())
                assertTrue(mcp.seen.any { it.headers["authorization"]?.startsWith("Bearer ") == true })
                // a second run with the same (remembered) client and the stored token neither registers again nor asks the IdP again
                val tokenCalls = idp.requests.count { it.path.endsWith("/token") }
                val again = runBlocking { Runner(engines, auth = AuthApplier(oauth())).run(Planner.plan(loaded), null, RunOptions(scriptsTrusted = true)) }
                assertTrue(again.items.single().passed)
                assertEquals(1, mcp.registrations.get()); assertEquals(tokenCalls, idp.requests.count { it.path.endsWith("/token") })
                engines.values.forEach { (it as? AutoCloseable)?.close() }
                } finally { meta.stop(0) }
            }
        }
    }
}
