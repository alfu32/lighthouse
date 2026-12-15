package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSHeader
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.Payload
import com.nimbusds.jose.crypto.MACSigner
import com.nimbusds.jose.jwk.JWK
import com.nimbusds.jose.jwk.JWKSet
import com.nimbusds.jose.jwk.RSAKey
import com.nimbusds.jwt.PlainJWT
import com.nimbusds.jwt.JWTClaimsSet
import java.time.Duration
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonPrimitive
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** Scripted in-memory HTTP for discovery/JWKS logic tests. */
private class ScriptedHttp(val clock: MutableClock) : TokenHttp {
    val routes = mutableMapOf<String, (TokenHttpRequest) -> TokenHttpResponse>()
    val requests = mutableListOf<TokenHttpRequest>()
    override suspend fun send(request: TokenHttpRequest): TokenHttpResponse {
        requests += request
        return routes[request.url]?.invoke(request) ?: TokenHttpResponse(404, emptyList(), "not found")
    }
}

class OidcTest {
    private val clock = MutableClock()
    private val issuer = "https://idp.example.com/tenant"
    private fun metadata(iss: String = issuer) = """{"issuer":"$iss","token_endpoint":"$iss/token","authorization_endpoint":"$iss/auth","jwks_uri":"$iss/jwks","scopes_supported":["openid"],"code_challenge_methods_supported":["S256"]}"""

    // ---- discovery -----------------------------------------------------------

    @Test fun `discovery tries openid-configuration then RFC 8414 insertion form`() = runBlocking {
        val http = ScriptedHttp(clock)
        http.routes["https://idp.example.com/.well-known/oauth-authorization-server/tenant"] = { TokenHttpResponse(200, emptyList(), metadata()) }
        val meta = OidcDiscovery(http, clock).discover(issuer)
        assertEquals("$issuer/token", meta.tokenEndpoint)
        assertEquals(listOf("$issuer/.well-known/openid-configuration", "https://idp.example.com/.well-known/oauth-authorization-server/tenant"), http.requests.map { it.url })
    }

    @Test fun `discovery rejects issuer mismatch and reports failure`() = runBlocking {
        val http = ScriptedHttp(clock)
        http.routes["$issuer/.well-known/openid-configuration"] = { TokenHttpResponse(200, emptyList(), metadata("https://evil.example.com")) }
        assertEquals("issuer_mismatch", assertFailsWith<OAuthException> { OidcDiscovery(http, clock).discover(issuer) }.error)
        assertEquals("discovery_failed", assertFailsWith<OAuthException> { OidcDiscovery(ScriptedHttp(clock), clock).discover(issuer) }.error)
    }

    @Test fun `discovery caches within ttl and revalidates with etag after`() = runBlocking {
        val http = ScriptedHttp(clock)
        http.routes["$issuer/.well-known/openid-configuration"] = { r ->
            if (r.headers.any { it.first == "If-None-Match" && it.second == "\"e1\"" }) TokenHttpResponse(304, emptyList(), "") else TokenHttpResponse(200, listOf("ETag" to "\"e1\""), metadata())
        }
        val d = OidcDiscovery(http, clock, Duration.ofMinutes(10))
        d.discover(issuer); d.discover(issuer + "/")
        assertEquals(1, http.requests.size, "second call served from cache (trailing slash tolerated)")
        clock.advanceSeconds(601)
        val meta = d.discover(issuer)
        assertEquals(2, http.requests.size); assertEquals("\"e1\"", http.requests.last().headers.single { it.first == "If-None-Match" }.second)
        assertEquals("$issuer/jwks", meta.jwksUri)
        d.discover(issuer, forceRefresh = true); assertEquals(3, http.requests.size)
    }

    @Test fun `metadata converts to an OAuthConfig`() = runBlocking {
        val http = ScriptedHttp(clock)
        http.routes["$issuer/.well-known/openid-configuration"] = { TokenHttpResponse(200, emptyList(), metadata()) }
        val cfg = OidcDiscovery(http, clock).discover(issuer).toOAuthConfig("c", ClientCredentials("id", "s"), listOf("openid"))
        assertEquals("$issuer/auth", cfg.authorizationEndpoint); assertEquals(listOf("openid"), cfg.scopes)
    }

    // ---- JWKS ----------------------------------------------------------------

    private fun jwksOf(vararg k: RSAKey) = JWKSet(k.map { it as JWK }).toString(true)

    @Test fun `jwks cache refetches on unknown kid but is rate limited`() = runBlocking {
        val k1 = TestTokens.rsaKey("k1"); val k2 = TestTokens.rsaKey("k2")
        val http = ScriptedHttp(clock)
        var current = jwksOf(k1)
        http.routes["$issuer/jwks"] = { TokenHttpResponse(200, emptyList(), current) }
        val cache = JwksCache(http, clock, minRefetchInterval = Duration.ofSeconds(10))
        assertNotNull(cache.keySet("$issuer/jwks", "k1").getKeyByKeyId("k1"))
        current = jwksOf(k1, k2) // rotation
        assertEquals(null, cache.keySet("$issuer/jwks", "k2").getKeyByKeyId("k2"), "too soon to refetch: protects the IdP from kid-spam")
        assertEquals(1, http.requests.size)
        clock.advanceSeconds(11)
        assertNotNull(cache.keySet("$issuer/jwks", "k2").getKeyByKeyId("k2"))
        assertEquals(2, http.requests.size)
        cache.keySet("$issuer/jwks", "k2"); assertEquals(2, http.requests.size, "known kid is served from cache")
    }

    // ---- ID token validation ---------------------------------------------------

    private val key = TestTokens.rsaKey("sig-1")
    private fun validator(extra: List<RSAKey> = emptyList(), secret: ByteArray? = null): IdTokenValidator {
        val http = ScriptedHttp(clock)
        http.routes["$issuer/jwks"] = { TokenHttpResponse(200, emptyList(), jwksOf(key, *extra.toTypedArray())) }
        return IdTokenValidator(JwksCache(http, clock), clock, hmacSecret = secret)
    }
    private val params = IdTokenParams(issuer, "my-client", "$issuer/jwks", nonce = "n-1", accessToken = "access-1")
    private fun token(overrides: Map<String, JsonPrimitive?> = emptyMap(), signer: RSAKey = key, aud: kotlinx.serialization.json.JsonElement = JsonPrimitive("my-client"), nonce: String? = "n-1", kid: String? = signer.keyID, sub: String? = "alice") =
        TestTokens.idToken(signer, issuer, aud, clock.instant(), nonce, "access-1", sub, overrides, kid)

    private fun errorsOf(t: String, p: IdTokenParams = params, v: IdTokenValidator = validator()) = runBlocking { v.validate(t, p) }

    @Test fun `valid id token passes`() {
        val r = errorsOf(token())
        assertTrue(r.valid, r.errors.toString()); assertEquals("alice", (r.claims!!["sub"] as JsonPrimitive).content)
    }

    @Test fun `each violated rule is reported`() {
        fun assertFails(t: String, needle: String, p: IdTokenParams = params, v: IdTokenValidator = validator()) {
            val r = errorsOf(t, p, v); assertTrue(!r.valid, "should be invalid: $needle")
            assertTrue(r.errors.any { needle in it }, "expected '$needle' in ${r.errors}")
        }
        assertFails(token(overrides = mapOf("iss" to JsonPrimitive("https://evil"))), "iss")
        assertFails(token(aud = JsonPrimitive("someone-else")), "aud")
        assertFails(token(aud = arr("my-client", "other")), "azp")
        assertTrue(errorsOf(token(aud = arr("my-client", "other"), overrides = mapOf("azp" to JsonPrimitive("my-client")))).valid)
        assertFails(token(nonce = "other"), "nonce")
        assertFails(token(overrides = mapOf("exp" to JsonPrimitive(clock.instant().epochSecond - 3600))), "expired")
        assertFails(token(overrides = mapOf("nbf" to JsonPrimitive(clock.instant().epochSecond + 3600))), "nbf")
        assertFails(token(overrides = mapOf("at_hash" to JsonPrimitive("AAAA"))), "at_hash")
        assertFails(token(overrides = mapOf("c_hash" to JsonPrimitive("AAAA"))), "c_hash", params.copy(code = "some-code"))
        assertFails(token(sub = null), "sub")
        assertFails(token(overrides = mapOf("iat" to null)), "iat")
        assertFails(token(), "auth_time", params.copy(maxAgeSec = 60))
    }

    @Test fun `clock skew is tolerated within the window only`() {
        assertTrue(errorsOf(token(overrides = mapOf("exp" to JsonPrimitive(clock.instant().epochSecond - 30)))).valid, "30s past exp is inside the 60s skew")
        assertTrue(!errorsOf(token(overrides = mapOf("exp" to JsonPrimitive(clock.instant().epochSecond - 61)))).valid)
    }

    @Test fun `signature failures forged kid unknown kid and tampered payload`() {
        val attacker = TestTokens.rsaKey("sig-1") // same kid, different key
        assertTrue(errorsOf(token(signer = attacker)).errors.contains("invalid signature"))
        assertTrue(errorsOf(token(kid = "unknown-kid")).errors.any { "no matching signing key" in it })
        val parts = token().split('.')
        val forged = JsonPrimitive("x").let { Codec.b64url("""{"iss":"$issuer","sub":"admin","aud":"my-client","iat":${clock.instant().epochSecond},"exp":${clock.instant().epochSecond + 600},"nonce":"n-1"}""".toByteArray()) }
        assertTrue(errorsOf("${parts[0]}.$forged.${parts[2]}").errors.contains("invalid signature"))
    }

    @Test fun `alg none, hmac confusion and garbage are rejected`() {
        val plain = PlainJWT(JWTClaimsSet.Builder().issuer(issuer).subject("a").audience("my-client").build()).serialize()
        assertTrue(!errorsOf(plain).valid)
        assertTrue(!errorsOf("not-a-jwt").valid)
        // HS256 token "signed" with the public key bytes must not be accepted when HS is not enabled
        val hs = JWSObject(JWSHeader.Builder(JWSAlgorithm.HS256).keyID("sig-1").build(), Payload("""{"iss":"$issuer","sub":"a","aud":"my-client","iat":1,"exp":9999999999}""")).also { it.sign(MACSigner(ByteArray(32))) }.serialize()
        assertTrue(errorsOf(hs).errors.any { "not allowed" in it })
    }

    @Test fun `hs256 id tokens validate only when a client secret is supplied`() {
        val secret = ByteArray(32) { 7 }
        val claims = """{"iss":"$issuer","sub":"a","aud":"my-client","iat":${clock.instant().epochSecond},"exp":${clock.instant().epochSecond + 60},"nonce":"n-1"}"""
        val t = JWSObject(JWSHeader.Builder(JWSAlgorithm.HS256).build(), Payload(claims)).also { it.sign(MACSigner(secret)) }.serialize()
        val p = params.copy(accessToken = null)
        assertTrue(errorsOf(t, p, validator(secret = secret)).valid)
        assertTrue(!errorsOf(t, p, validator(secret = ByteArray(32) { 8 })).valid)
    }

    @Test fun `multiple errors accumulate`() {
        val r = errorsOf(token(overrides = mapOf("iss" to JsonPrimitive("x"), "exp" to JsonPrimitive(1)), nonce = "bad", aud = JsonPrimitive("nope")))
        assertTrue(r.errors.size >= 4, r.errors.toString())
    }

    // ---- userinfo, logout, and an end-to-end OIDC login --------------------------

    @Test fun `end to end oidc code flow with discovery id token validation and userinfo`() = runBlocking {
        FakeOAuthServer(clock).use { s ->
            val http = JdkTokenHttp()
            val meta = OidcDiscovery(http, clock, allowInsecure = false).discover(s.issuer)
            assertEquals(s.issuer, meta.issuer); assertTrue("S256" in meta.codeChallengeMethodsSupported)
            val cfg = meta.toOAuthConfig("oidc", ClientCredentials(s.clientId, s.clientSecret), listOf("openid", "profile"))
            val validator = IdTokenValidator(JwksCache(http, clock), clock)
            val nonce = "nonce-" + System.nanoTime()
            LoopbackRedirectListener.start(timeoutMs = 20_000).use { listener ->
                val events = OAuthFlows(http, clock).authorizationCode(
                    cfg, listener, browser = { thread { ScriptedBrowser.completeLogin(it) }; true }, nonce = nonce,
                    extraAuthorizeParams = OidcAuthParams(prompt = "login").toParams(),
                    idTokenCheck = validator.checker(meta.issuer, s.clientId, meta.jwksUri),
                ).toList()
                val tokens = (events.last() as FlowEvent.Completed).tokens
                val id = assertNotNull(tokens.idToken)
                val inspected = runBlocking { TokenInspector.inspectAndValidate(id, validator, IdTokenParams(meta.issuer, s.clientId, meta.jwksUri, nonce, tokens.accessToken), clock.instant()) }
                assertTrue(inspected.validation!!.valid, inspected.validation.errors.toString())
                assertEquals(TimeStatus.VALID, inspected.timeStatus)
                val user = OidcClient.userinfo(http, meta.userinfoEndpoint!!, tokens.accessToken, expectedSub = "alice")
                assertEquals("alice@example.test", (user["email"] as JsonPrimitive).content)
                assertEquals("userinfo_failed", assertFailsWith<OAuthException> { runBlocking { OidcClient.userinfo(http, meta.userinfoEndpoint!!, tokens.accessToken, expectedSub = "bob") } }.error)
                assertEquals("userinfo_failed", assertFailsWith<OAuthException> { runBlocking { OidcClient.userinfo(http, meta.userinfoEndpoint!!, "bogus") } }.error)
            }
            assertEquals("prompt", s.calls.last { it.path == "/authorize" }.form.keys.first { it == "prompt" })
        }
    }

    @Test fun `end to end rejects an id token with the wrong nonce`() = runBlocking {
        FakeOAuthServer(clock).use { s ->
            val http = JdkTokenHttp()
            val meta = OidcDiscovery(http, clock).discover(s.issuer)
            val cfg = meta.toOAuthConfig("oidc", ClientCredentials(s.clientId, s.clientSecret), listOf("openid"))
            val validator = IdTokenValidator(JwksCache(http, clock), clock)
            // The flow sends nonce "A" to the IdP but the check expects "B": a replayed/foreign token must fail.
            LoopbackRedirectListener.start(timeoutMs = 20_000).use { l ->
                val flow = OAuthFlows(http, clock).authorizationCode(cfg, l, browser = { thread { ScriptedBrowser.completeLogin(it) }; true }, nonce = "A",
                    idTokenCheck = IdTokenCheck { idt, at, code, _ -> validator.validate(idt, IdTokenParams(meta.issuer, s.clientId, meta.jwksUri, "B", at, code)) })
                assertEquals("invalid_id_token", assertFailsWith<OAuthException> { runBlocking { flow.toList() } }.error)
            }
        }
    }

    @Test fun `end session url`() {
        val u = OidcClient.endSessionUrl("https://idp/logout", "IDT", "https://app/bye", "s1", "cid")
        val q = Form.decode(java.net.URI(u).rawQuery).toMap()
        assertEquals(mapOf("id_token_hint" to "IDT", "post_logout_redirect_uri" to "https://app/bye", "state" to "s1", "client_id" to "cid"), q)
        assertEquals("https://idp/logout", OidcClient.endSessionUrl("https://idp/logout"))
    }
}
