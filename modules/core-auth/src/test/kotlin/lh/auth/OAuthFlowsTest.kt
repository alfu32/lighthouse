package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import java.net.URI
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OAuthFlowsTest {
    private val clock = MutableClock()
    private val server = FakeOAuthServer(clock)
    private val flows = OAuthFlows(JdkTokenHttp(), clock, Sleeper { clock.advanceSeconds(it / 1000) })

    @AfterTest fun stop() = server.close()

    private fun lastToken() = server.calls.last { it.path == "/token" }

    @Test fun `client credentials with basic auth urlencodes credentials`() = runBlocking {
        val t = flows.clientCredentials(config(server)).awaitTokens()
        assertTrue(t.accessToken.startsWith("at-"))
        assertNull(t.refreshToken)
        assertEquals(clock.millis() + 3_600_000, t.expiresAt)
        val call = lastToken()
        val expectedBasic = "Basic " + java.util.Base64.getEncoder().encodeToString("app:${Form.enc("s3cret & more")}".toByteArray())
        assertEquals(expectedBasic, call.headers["authorization"])
        assertEquals("client_credentials", call.form["grant_type"]); assertEquals("read write", call.form["scope"])
        assertFalse("client_secret" in call.form, "secret must not be in the body with basic auth")
    }

    @Test fun `client_secret_post sends credentials in body`() = runBlocking {
        flows.clientCredentials(config(server, ClientAuthMethod.CLIENT_SECRET_POST)).awaitTokens()
        val call = lastToken()
        assertNull(call.headers["authorization"])
        assertEquals("s3cret & more", call.form["client_secret"]); assertEquals("app", call.form["client_id"])
    }

    @Test fun `audience resource and extra params and headers are sent`() = runBlocking {
        val cfg = config(server).copy(audience = "https://api", resource = "https://res", extraTokenParams = listOf("tenant" to "t1"), extraHeaders = listOf("X-Trace" to "7"))
        flows.clientCredentials(cfg).awaitTokens()
        val c = lastToken()
        assertEquals("https://api", c.form["audience"]); assertEquals("https://res", c.form["resource"]); assertEquals("t1", c.form["tenant"]); assertEquals("7", c.headers["x-trace"])
    }

    @Test fun `password grant and bad credentials`() = runBlocking {
        val t = flows.password(config(server), "alice", "pw").awaitTokens()
        assertNotNull(t.refreshToken)
        val e = assertFailsWith<OAuthException> { flows.password(config(server), "alice", "nope").awaitTokens() }
        assertEquals("invalid_grant", e.error); assertEquals("bad credentials", e.description); assertEquals(400, e.status)
    }

    @Test fun `refresh keeps the old refresh token when server omits a new one`() = runBlocking {
        val first = flows.password(config(server), "alice", "pw").awaitTokens()
        server.omitRefreshOnRefresh = true
        val second = flows.refresh(config(server), first.refreshToken!!).awaitTokens()
        assertEquals(first.refreshToken, second.refreshToken)
        assertTrue(second.accessToken != first.accessToken)
        server.omitRefreshOnRefresh = false
        assertTrue(flows.refresh(config(server), first.refreshToken!!).awaitTokens().refreshToken != first.refreshToken)
    }

    @Test fun `error responses map to OAuthException`() = runBlocking {
        val bad = config(server).copy(client = ClientCredentials("app", "wrong"))
        val e = assertFailsWith<OAuthException> { flows.clientCredentials(bad).awaitTokens() }
        assertEquals("invalid_client", e.error); assertEquals(401, e.status)
        server.tokenEndpointStatusOverride = 502
        val h = assertFailsWith<OAuthException> { flows.clientCredentials(config(server)).awaitTokens() }
        assertEquals("http_error", h.error); assertEquals(502, h.status)
    }

    @Test fun `private_key_jwt authenticates with a signed assertion`() = runBlocking {
        val key = TestTokens.rsaKey("client-key")
        server.clientPublicKey = key.toRSAPublicKey()
        val cfg = config(server).copy(client = ClientCredentials("app", null, ClientAuthMethod.PRIVATE_KEY_JWT, JwtKey.Rsa(key.toRSAPrivateKey()), JWSAlgorithm.RS256, "client-key"))
        flows.clientCredentials(cfg).awaitTokens()
        val c = lastToken()
        assertEquals("urn:ietf:params:oauth:client-assertion-type:jwt-bearer", c.form["client_assertion_type"])
        assertNull(c.headers["authorization"])
        val other = TestTokens.rsaKey("evil")
        val e = assertFailsWith<OAuthException> { flows.clientCredentials(cfg.copy(client = cfg.client.copy(signingKey = JwtKey.Rsa(other.toRSAPrivateKey())))).awaitTokens() }
        assertEquals("invalid_client", e.error)
    }

    @Test fun `client_secret_jwt sends an HS256 assertion`() = runBlocking {
        val cfg = config(server, ClientAuthMethod.CLIENT_SECRET_JWT)
        // The fake server does not know the HS key; only verify the request shape through the 401 it returns.
        runCatching { flows.clientCredentials(cfg).awaitTokens() }
        val c = lastToken()
        assertEquals(3, c.form["client_assertion"]!!.split('.').size)
        assertTrue(c.form["client_assertion"]!!.let { String(Codec.b64urlDecode(it.substringBefore('.'))) }.contains("HS256"))
    }

    @Test fun `device flow polls honouring pending and slow_down`() = runBlocking {
        val sleeps = mutableListOf<Long>()
        val f = OAuthFlows(JdkTokenHttp(), clock, Sleeper { sleeps += it; clock.advanceSeconds(it / 1000) })
        val events = f.deviceAuthorization(config(server)).toList()
        val prompt = events.filterIsInstance<FlowEvent.DevicePrompt>().single()
        assertEquals("WDJB-MJHT", prompt.userCode); assertEquals("${server.base}/activate", prompt.verificationUri)
        assertEquals(listOf(1000L, 1000L, 6000L), sleeps, "interval 1s, then +5s after slow_down")
        assertEquals(3, events.count { it is FlowEvent.Polling })
        assertTrue(events.last() is FlowEvent.Completed)
        val poll = lastToken()
        assertEquals("dev-1", poll.form["device_code"]); assertFalse("scope" in poll.form, "no scope on polling requests")
    }

    @Test fun `device flow denied and expired`() = runBlocking {
        server.deviceDenied = true
        assertEquals("access_denied", assertFailsWith<OAuthException> { flows.deviceAuthorization(config(server)).toList() }.error)
        server.deviceDenied = false
        val slowClock = OAuthFlows(JdkTokenHttp(), clock, Sleeper { clock.advanceSeconds(1000) }) // each sleep jumps past expires_in=600
        assertEquals("expired_token", assertFailsWith<OAuthException> { slowClock.deviceAuthorization(config(server)).toList() }.error)
    }

    @Test fun `jwt bearer grant forwards the assertion`() = runBlocking {
        val key = TestTokens.rsaKey("k")
        val assertion = Jwt.sign(JWSAlgorithm.RS256, JwtKey.Rsa(key.toRSAPrivateKey()), Jwt.standardClaims("svc", "alice", "${server.base}/token", clock), key.keyID)
        flows.jwtBearer(config(server), assertion).awaitTokens()
        assertEquals(assertion, lastToken().form["assertion"])
        assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.jwtBearer(config(server), "garbage").awaitTokens() }.error)
    }

    @Test fun `token exchange`() = runBlocking {
        flows.tokenExchange(config(server), "subject-123", requestedTokenType = "urn:ietf:params:oauth:token-type:access_token").awaitTokens()
        val c = lastToken()
        assertEquals("subject-123", c.form["subject_token"]); assertEquals("urn:ietf:params:oauth:token-type:access_token", c.form["subject_token_type"])
    }

    // ---- authorization code ------------------------------------------------

    @Test fun `authorization code with PKCE over the loopback listener`() = runBlocking {
        LoopbackRedirectListener.start(timeoutMs = 20_000).use { listener ->
            assertTrue(listener.redirectUri.startsWith("http://127.0.0.1:"))
            var authorizeUrl = ""
            val events = flows.authorizationCode(config(server), listener, browser = { url ->
                authorizeUrl = url
                thread { ScriptedBrowser.completeLogin(url) }
                true
            }).toList()
            val params = Form.decode(URI(authorizeUrl).rawQuery).toMap()
            assertEquals("code", params["response_type"]); assertEquals("S256", params["code_challenge_method"])
            assertEquals(listener.redirectUri, params["redirect_uri"]); assertEquals("read write", params["scope"])
            val tokens = (events.last() as FlowEvent.Completed).tokens
            val tokenCall = lastToken()
            assertEquals("authorization_code", tokenCall.form["grant_type"])
            assertEquals(params["code_challenge"], Pkce.challenge(tokenCall.form["code_verifier"]!!, PkceMethod.S256), "verifier matches challenge")
            assertEquals(listener.redirectUri, tokenCall.form["redirect_uri"])
            assertTrue(tokens.accessToken.startsWith("at-")); assertNotNull(tokens.refreshToken)
            assertTrue(events.any { it is FlowEvent.AwaitingRedirect })
        }
    }

    @Test fun `manual paste fallback completes the flow`() = runBlocking {
        val src = ManualRedirectSource("http://127.0.0.1:9/callback") { "" } // replaced below to need the URL
        var authorizeUrl = ""
        val manual = object : RedirectSource {
            override val redirectUri = src.redirectUri
            override suspend fun awaitCallback(): Map<String, String> =
                ManualRedirectSource(redirectUri) { ScriptedBrowser.authorize(authorizeUrl) }.awaitCallback()
        }
        val ev = flows.authorizationCode(config(server), manual, browser = { authorizeUrl = it; false }).toList()
        assertTrue(ev.any { it is FlowEvent.Info }, "tells the user to open the URL themselves")
        assertTrue(ev.last() is FlowEvent.Completed)
    }

    @Test fun `public client PKCE none sends no verifier`() = runBlocking {
        val cfg = config(server).copy(client = ClientCredentials("app", null, ClientAuthMethod.NONE))
        val manual = ManualRedirectSource("http://127.0.0.1:9/cb") { "" }
        var url = ""
        val src = object : RedirectSource { override val redirectUri = manual.redirectUri; override suspend fun awaitCallback() = ManualRedirectSource(redirectUri) { ScriptedBrowser.authorize(url) }.awaitCallback() }
        flows.authorizationCode(cfg, src, browser = { url = it; false }, pkce = PkceMethod.NONE).awaitTokens()
        assertFalse("code_verifier" in lastToken().form); assertFalse("code_challenge" in server.calls.last { it.path == "/authorize" }.form)
    }

    @Test fun `state mismatch is rejected before any token request`() = runBlocking {
        val src = ManualRedirectSource("http://127.0.0.1:9/cb") { "http://127.0.0.1:9/cb?code=abc&state=WRONG" }
        val before = server.calls.count { it.path == "/token" }
        val e = assertFailsWith<OAuthException> { flows.authorizationCode(config(server), src).toList() }
        assertEquals("invalid_state", e.error)
        assertEquals(before, server.calls.count { it.path == "/token" })
    }

    @Test fun `authorization error from the redirect is surfaced`() = runBlocking {
        server.denyAuthorize = true
        var url = ""
        val src = object : RedirectSource { override val redirectUri = "http://127.0.0.1:9/cb"; override suspend fun awaitCallback() = ManualRedirectSource(redirectUri) { ScriptedBrowser.authorize(url) }.awaitCallback() }
        val e = assertFailsWith<OAuthException> { flows.authorizationCode(config(server), src, browser = { url = it; false }).toList() }
        assertEquals("access_denied", e.error); assertEquals("User said no", e.description)
    }

    @Test fun `OIDC authorization params and nonce are included in the URL`() {
        val url = OAuthFlows.buildAuthorizeUrl(config(server, scopes = listOf("openid", "profile")), "${server.base}/authorize", "http://127.0.0.1:1/cb", "st", null, "nn", OidcAuthParams(prompt = "login", loginHint = "a@b.c", acrValues = "urn:mfa", maxAge = 60).toParams())
        val q = Form.decode(URI(url).rawQuery).toMap()
        assertEquals("openid profile", q["scope"]); assertEquals("nn", q["nonce"]); assertEquals("login", q["prompt"])
        assertEquals("a@b.c", q["login_hint"]); assertEquals("urn:mfa", q["acr_values"]); assertEquals("60", q["max_age"])
    }

    // ---- security checks ----------------------------------------------------

    @Test fun `plain http endpoints are refused except loopback`() = runBlocking {
        var called = false
        val f = OAuthFlows({ called = true; error("must not be called") }, clock)
        val cfg = config(server).copy(tokenEndpoint = "http://idp.example.com/token")
        assertEquals("insecure_endpoint", assertFailsWith<OAuthException> { f.clientCredentials(cfg).awaitTokens() }.error)
        assertFalse(called)
        EndpointPolicy.require("https://idp.example.com/token"); EndpointPolicy.require("http://localhost:8080/t"); EndpointPolicy.require("http://127.0.0.1/t")
        EndpointPolicy.require("http://idp.example.com/token", allowInsecure = true)
        assertFailsWith<OAuthException> { EndpointPolicy.require("ftp://x/y") }
    }

    @Test fun `loopback listener refuses non loopback bind and unknown paths`() {
        assertFailsWith<IllegalArgumentException> { LoopbackRedirectListener.start(host = "0.0.0.0") }
        LoopbackRedirectListener.start(timeoutMs = 300).use { l ->
            val client = java.net.http.HttpClient.newHttpClient()
            val resp = client.send(java.net.http.HttpRequest.newBuilder(URI.create(l.redirectUri.replace("/callback", "/other"))).build(), java.net.http.HttpResponse.BodyHandlers.discarding())
            assertEquals(404, resp.statusCode())
            val e = assertFailsWith<OAuthException> { runBlocking { l.awaitCallback() } }
            assertEquals("timeout", e.error)
        }
    }

    @Test fun `tracing a full flow never leaks secrets`() = runBlocking {
        val trace = FlowTrace()
        val f = OAuthFlows(TracingHttp(JdkTokenHttp(), trace), clock)
        val t = f.password(config(server), "alice", "pw").awaitTokens()
        val text = trace.toText()
        for (secret in listOf("pw", t.accessToken, t.refreshToken!!, "s3cret")) assertFalse(Regex("(?<![A-Za-z0-9])${Regex.escape(secret)}(?![A-Za-z0-9])").containsMatchIn(text.replace("grant_type=password", "")), "$secret leaked:\n$text")
        assertTrue("[REDACTED]" in text)
    }
}
