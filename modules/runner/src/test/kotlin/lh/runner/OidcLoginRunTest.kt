package lh.runner

import kotlinx.coroutines.runBlocking
import lh.auth.BrowserLauncher
import lh.auth.Form
import lh.auth.InMemoryTokenStore
import lh.auth.OAuthException
import lh.auth.TokenInspector
import lh.http.HttpEngineConfig
import lh.idp.IdpClient
import lh.idp.IdpConfig
import lh.idp.IdpUser
import lh.idp.MockIdp
import lh.idp.SigningAlg
import lh.idp.SigningConfig
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CompletableFuture
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Browser login (authorization code + PKCE, OpenID Connect) through [OAuthRuntime] against the in-process mock IdP. The "browser"
 * is a launcher that follows the redirects with plain HTTP on 127.0.0.1; no real browser is started.
 */
class OidcLoginRunTest {
    private fun http() = EngineTokenHttp(Engines.default(HttpEngineConfig(cookieStore = null)).getValue("http"))

    /** Follows the authorize URL's redirects (login is automatic: the IdP auto-approves) and delivers the final one to the address the app listens on. */
    private class FakeBrowser : BrowserLauncher {
        val urls = mutableListOf<String>()
        /** The last redirect target, which is what a paste-back would carry. */
        @Volatile var finalLocation: String? = null
        @Volatile var deliver = true
        override fun open(url: String): Boolean {
            urls += url
            thread(isDaemon = true) {
                val c = HttpClient.newBuilder().followRedirects(HttpClient.Redirect.NEVER).build()
                var next = url
                repeat(5) {
                    val r = c.send(HttpRequest.newBuilder(URI(next)).GET().build(), HttpResponse.BodyHandlers.discarding())
                    val loc = r.headers().firstValue("location").orElse(null) ?: return@thread
                    val target = URI(next).resolve(loc)
                    if ("code" in Form.decode(target.rawQuery.orEmpty()).toMap() || "error" in Form.decode(target.rawQuery.orEmpty()).toMap()) {
                        finalLocation = target.toString()
                        // the app listens on loopback; a name like `localhost` is only what the provider was told
                        if (deliver && target.host in setOf("127.0.0.1", "localhost")) c.send(HttpRequest.newBuilder(URI(target.toString().replace("://localhost", "://127.0.0.1"))).GET().build(), HttpResponse.BodyHandlers.discarding())
                        return@thread
                    }
                    next = target.toString()
                }
            }
            return true
        }
    }

    private fun idp(signing: SigningConfig = SigningConfig(), redirect: String = "http://127.0.0.1/callback") = MockIdp.start(IdpConfig(
        clients = listOf(IdpClient("my-client", redirectUris = listOf(redirect), requirePkce = true)),
        users = listOf(IdpUser("alice", "pw", claims = mapOf("email" to "alice@example.test", "name" to "Alice A"))),
        autoApprove = true, signing = signing,
    ))

    private fun config(idp: MockIdp, vararg extra: Pair<String, String>) = mapOf(
        "grant_type" to "authorization_code", "issuer" to idp.issuer, "client_id" to "my-client", "scope" to "openid profile email",
    ) + extra

    private fun runtime(browser: BrowserLauncher, store: InMemoryTokenStore = InMemoryTokenStore(), manual: (suspend () -> String)? = null) =
        OAuthRuntime(http(), "c", store, browser, manualCallback = manual)

    @Test fun `an OIDC login sends state, nonce and PKCE, checks the ID token and keeps the tokens`() = runBlocking<Unit> {
        idp().use { idp ->
            val browser = FakeBrowser()
            val got = runtime(browser).token(config(idp)).token
            val q = Form.decode(URI(browser.urls.single()).rawQuery).toMap()
            assertEquals("code", q["response_type"]); assertEquals("S256", q["code_challenge_method"])
            assertTrue(q["redirect_uri"]!!.matches(Regex("http://127\\.0\\.0\\.1:\\d+/callback")), q["redirect_uri"])
            assertTrue(!q["state"].isNullOrEmpty()); assertTrue(!q["nonce"].isNullOrEmpty(), "an OIDC login carries a nonce")
            assertEquals("openid profile email", q["scope"])
            val id = TokenInspector.inspect(assertNotNull(got.idToken)).claims!!
            assertEquals(q["nonce"], (id["nonce"] as kotlinx.serialization.json.JsonPrimitive).content, "the ID token answers the nonce of the request")
        }
    }

    @Test fun `a plain OAuth login without the openid scope sends no nonce`() = runBlocking<Unit> {
        idp().use { idp ->
            val browser = FakeBrowser()
            runtime(browser).token(config(idp, "scope" to "profile"))
            assertTrue("nonce" !in Form.decode(URI(browser.urls.single()).rawQuery).toMap())
        }
    }

    @Test fun `an ID token with an unusable signature is refused, unless the check is switched off`() = runBlocking<Unit> {
        idp(SigningConfig(alg = SigningAlg.HS256, hmacSecret = "a-long-shared-secret-for-the-mock-0123456789")).use { idp ->
            val e = assertFailsWith<OAuthException> { runtime(FakeBrowser()).token(config(idp)) }
            assertEquals("invalid_id_token", e.error); assertTrue("HS256" in e.message!!, e.message)
            val ok = runtime(FakeBrowser()).token(config(idp, "validate_id_token" to "false")).token
            assertNotNull(ok.idToken)
        }
    }

    @Test fun `without an issuer the login works but nothing can be checked`() = runBlocking<Unit> {
        idp().use { idp ->
            val e = idp.endpoints
            val raw = mapOf("grant_type" to "authorization_code", "authorization_url" to e.authorization, "access_token_url" to e.token, "client_id" to "my-client", "scope" to "openid")
            assertNotNull(runtime(FakeBrowser()).token(raw).token.idToken)
        }
    }

    @Test fun `localhost in the redirect URI is sent to the provider as typed`() = runBlocking<Unit> {
        idp(redirect = "http://localhost/auth/return").use { idp ->
            val browser = FakeBrowser()
            runtime(browser).token(config(idp, "redirect_uri" to "http://localhost/auth/return"))
            assertTrue(Form.decode(URI(browser.urls.single()).rawQuery).toMap()["redirect_uri"]!!.matches(Regex("http://localhost:\\d+/auth/return")))
        }
    }

    @Test fun `a fixed redirect URI keeps its port at every login`() = runBlocking<Unit> {
        val port = java.net.ServerSocket(0, 1, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        idp(redirect = "http://127.0.0.1:$port/callback").use { idp ->
            val browser = FakeBrowser()
            val raw = config(idp, "redirect_uri" to "http://127.0.0.1:$port/callback", "id" to "fixed")
            repeat(2) { runtime(browser, InMemoryTokenStore()).token(raw) }
            assertEquals(listOf("http://127.0.0.1:$port/callback"), browser.urls.map { Form.decode(URI(it).rawQuery).toMap()["redirect_uri"] }.distinct())
        }
    }

    @Test fun `an https redirect URI needs the pasted URL and then completes the login`() = runBlocking<Unit> {
        idp(redirect = "https://app.example.test/cb").use { idp ->
            val raw = config(idp, "redirect_uri" to "https://app.example.test/cb")
            val e = assertFailsWith<OAuthException> { runtime(FakeBrowser().also { it.deliver = false }).token(raw) }
            assertEquals("invalid_config", e.error); assertTrue("--oauth-callback-url" in e.message!!)
            val browser = FakeBrowser().also { it.deliver = false }
            val pasted = CompletableFuture<String>()
            thread(isDaemon = true) { while (browser.finalLocation == null) Thread.sleep(20); pasted.complete(browser.finalLocation!!) }
            val t = runtime(browser, manual = { pasted.get() }).token(raw).token
            assertNotNull(t.idToken)
        }
    }

    @Test fun `an error redirect fails the login with the provider's error`() = runBlocking<Unit> {
        // the client is not allowed to use this scope: the provider answers with error=invalid_scope
        MockIdp.start(IdpConfig(clients = listOf(IdpClient("my-client", redirectUris = listOf("http://127.0.0.1/callback"), scopes = listOf("openid"))), users = listOf(IdpUser("alice", "pw")), autoApprove = true)).use { idp ->
            val e = assertFailsWith<OAuthException> { runtime(FakeBrowser()).token(config(idp, "scope" to "openid admin")) }
            assertEquals("invalid_scope", e.error)
        }
    }
}
