package lh.idp

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import lh.auth.IdTokenValidator
import lh.auth.JdkTokenHttp
import lh.auth.JwksCache
import lh.auth.LoopbackRedirectListener
import lh.auth.OAuthException
import lh.auth.OAuthFlows
import lh.auth.OidcClient
import lh.auth.OidcDiscovery
import lh.auth.Pkce
import lh.auth.PkceMethod
import lh.auth.awaitTokens

/** The authorization-code grant driven end to end by core-auth's real client code, plus the ways it must fail. */
class AuthCodeFlowTest {
    private val scopes = listOf("openid", "profile", "email", "offline_access")

    private fun authorizeUrl(idp: MockIdp, client: String = "web", redirect: String = "http://127.0.0.1:5555/callback", challenge: String? = null, method: String = "S256", state: String = "st1", scope: String = "openid profile", extra: List<Pair<String, String>> = emptyList()) =
        Resp.withQuery(idp.endpoints.authorization, listOfNotNull("response_type" to "code", "client_id" to client, "redirect_uri" to redirect, "scope" to scope, "state" to state, challenge?.let { "code_challenge" to it }, challenge?.let { "code_challenge_method" to method }) + extra)

    private fun codeFor(idp: MockIdp, challenge: String?, client: String = "web", redirect: String = "http://127.0.0.1:5555/callback"): String {
        val r = Http().authorize(authorizeUrl(idp, client, redirect, challenge))
        assertEquals(302, r.status, r.body)
        return assertNotNull(r.locationParams()["code"])
    }

    private fun tokenForm(code: String, verifier: String?, redirect: String = "http://127.0.0.1:5555/callback", client: String = "web") =
        listOfNotNull("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect, verifier?.let { "code_verifier" to it }, if (client == "spa") "client_id" to "spa" else null)

    @Test fun fullFlowWithPkceAutoApproveValidatesIdTokenAndUserinfo() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val http = JdkTokenHttp()
            val meta = OidcDiscovery(http).discover(idp.issuer)
            val cfg = meta.toOAuthConfig("web", idp.oauthConfig("web").client, scopes)
            val validator = IdTokenValidator(JwksCache(http))
            LoopbackRedirectListener.start().use { listener ->
                val tokens = OAuthFlows(http).authorizationCode(
                    cfg, listener, DrivingBrowser(), PkceMethod.S256, nonce = "n-123",
                    idTokenCheck = validator.checker(meta.issuer, "web", meta.jwksUri),
                ).awaitTokens()
                assertTrue(tokens.idToken != null && tokens.refreshToken != null)
                val claims = claimsOf(tokens.accessToken)
                assertEquals("alice", claims.subject)
                assertEquals(idp.issuer, claims.issuer)
                assertEquals(listOf("admin", "dev"), claims.getStringListClaim("roles"))
                val id = claimsOf(tokens.idToken!!)
                assertEquals("n-123", id.getStringClaim("nonce"))
                assertEquals("alice@example.test", id.getStringClaim("email"))
                assertEquals(true, id.getBooleanClaim("email_verified"))
                val info = OidcClient.userinfo(http, meta.userinfoEndpoint!!, tokens.accessToken, expectedSub = "alice")
                assertEquals("Alice A", (info["name"] as kotlinx.serialization.json.JsonPrimitive).content)
            }
        }
    }

    @Test fun loginPageFlowSignsInAndEchoesState() = suspendTest {
        MockIdp.start(Fx.config(autoApprove = false)).use { idp ->
            val pair = Pkce.generate()
            val http = Http()
            val page = http.get(authorizeUrl(idp, challenge = pair.challenge))
            assertEquals(200, page.status)
            assertTrue("Web App" in page.body && "name=\"password\"" in page.body)
            // wrong password re-renders the form
            val bad = http.authorize(authorizeUrl(idp, challenge = pair.challenge), "alice", "nope")
            assertEquals(200, bad.status); assertTrue("Invalid username or password" in bad.body)
            val ok = http.authorize(authorizeUrl(idp, challenge = pair.challenge), "alice", "pw1")
            assertEquals(302, ok.status)
            assertEquals("st1", ok.locationParams()["state"])
            assertEquals(idp.issuer, ok.locationParams()["iss"])
            assertTrue(ok.header("set-cookie")!!.contains("lh_idp="))
            val tok = Http(false).post(idp.endpoints.token, tokenForm(ok.locationParams()["code"]!!, pair.verifier), basic("web", Fx.WEB_SECRET))
            assertEquals(200, tok.status, tok.body)
        }
    }

    @Test fun denyingReturnsAccessDeniedWithState() = suspendTest {
        MockIdp.start(Fx.config(autoApprove = false)).use { idp ->
            val http = Http()
            val first = http.get(authorizeUrl(idp))
            val hidden = Regex("""name="([^"]*)" value="([^"]*)"""").findAll(first.body).map { it.groupValues[1] to it.groupValues[2] }.toList()
            val r = http.post(idp.endpoints.authorization, hidden + ("action" to "deny"))
            assertEquals("access_denied", r.locationParams()["error"]); assertEquals("st1", r.locationParams()["state"])
        }
    }

    @Test fun badPkceVerifierIsRejectedAndBurnsTheCode() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val pair = Pkce.generate()
            val code = codeFor(idp, pair.challenge)
            val wrong = Pkce.generate().verifier
            val r = Http(false).post(idp.endpoints.token, tokenForm(code, wrong), basic("web", Fx.WEB_SECRET))
            assertEquals(400, r.status); assertEquals("invalid_grant", r.str("error"))
            // the correct verifier no longer helps: the code was consumed by the failed attempt
            val again = Http(false).post(idp.endpoints.token, tokenForm(code, pair.verifier), basic("web", Fx.WEB_SECRET))
            assertEquals("invalid_grant", again.str("error"))
        }
    }

    @Test fun missingVerifierWhenChallengeWasSent() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val code = codeFor(idp, Pkce.generate().challenge)
            val r = Http(false).post(idp.endpoints.token, tokenForm(code, null), basic("web", Fx.WEB_SECRET))
            assertEquals("invalid_grant", r.str("error")); assertTrue("code_verifier" in r.str("error_description")!!)
        }
    }

    @Test fun plainPkceMethodWorks() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val pair = Pkce.generate(PkceMethod.PLAIN)
            val r = Http().authorize(authorizeUrl(idp, challenge = pair.challenge, method = "plain"))
            val tok = Http(false).post(idp.endpoints.token, tokenForm(r.locationParams()["code"]!!, pair.verifier), basic("web", Fx.WEB_SECRET))
            assertEquals(200, tok.status, tok.body)
        }
    }

    @Test fun unregisteredRedirectUriIsShownNotFollowed() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val r = Http().get(authorizeUrl(idp, redirect = "http://evil.example/callback"))
            assertEquals(400, r.status); assertNull(r.location)
            assertTrue("redirect_uri is not registered" in r.body)
            val unknown = Http().get(authorizeUrl(idp, client = "nobody"))
            assertEquals(400, unknown.status); assertNull(unknown.location)
        }
    }

    @Test fun redirectUriMustRepeatAtTokenEndpoint() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val code = codeFor(idp, null)
            val r = Http(false).post(idp.endpoints.token, tokenForm(code, null, redirect = "http://127.0.0.1:6666/callback"), basic("web", Fx.WEB_SECRET))
            assertEquals("invalid_grant", r.str("error")); assertTrue("redirect_uri" in r.str("error_description")!!)
        }
    }

    @Test fun expiredCodeIsRejected() = suspendTest {
        val clock = MutableClock()
        MockIdp.start(Fx.config(), clock).use { idp ->
            val code = codeFor(idp, null)
            clock.advanceSeconds(120)
            val r = Http(false).post(idp.endpoints.token, tokenForm(code, null), basic("web", Fx.WEB_SECRET))
            assertEquals("invalid_grant", r.str("error")); assertTrue("expired" in r.str("error_description")!!)
        }
    }

    @Test fun reusedCodeFailsAndRevokesWhatItAlreadyIssued() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val code = codeFor(idp, null)
            val first = Http(false).post(idp.endpoints.token, tokenForm(code, null), basic("web", Fx.WEB_SECRET))
            assertEquals(200, first.status, first.body)
            val replay = Http(false).post(idp.endpoints.token, tokenForm(code, null), basic("web", Fx.WEB_SECRET))
            assertEquals("invalid_grant", replay.str("error"))
            val intro = Http(false).post(idp.endpoints.introspection, listOf("token" to first.str("access_token")!!), basic("web", Fx.WEB_SECRET))
            assertEquals("false", intro.str("active"))
            val refresh = Http(false).post(idp.endpoints.token, listOf("grant_type" to "refresh_token", "refresh_token" to first.str("refresh_token")!!), basic("web", Fx.WEB_SECRET))
            assertEquals("invalid_grant", refresh.str("error"))
        }
    }

    @Test fun codeIsBoundToItsClient() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val code = codeFor(idp, null)
            val r = Http(false).post(idp.endpoints.token, tokenForm(code, null) + ("client_id" to "spa"))
            assertEquals("invalid_grant", r.str("error"))
        }
    }

    @Test fun badClientSecretIsInvalidClient() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val code = codeFor(idp, null)
            val r = Http(false).post(idp.endpoints.token, tokenForm(code, null), basic("web", "wrong"))
            assertEquals(401, r.status); assertEquals("invalid_client", r.str("error"))
            assertTrue(r.header("www-authenticate")!!.startsWith("Basic"))
            // through the real client it surfaces as an OAuthException
            val cfg = idp.oauthConfig("web").let { it.copy(client = it.client.copy(clientSecret = "wrong")) }
            val e = assertFailsWith<OAuthException> { OAuthFlows(JdkTokenHttp()).clientCredentials(cfg).awaitTokens() }
            assertEquals("invalid_client", e.error)
        }
    }

    @Test fun publicClientMustUsePkceWhenRequired() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val r = Http().authorize(authorizeUrl(idp, client = "spa"))
            assertEquals("invalid_request", r.locationParams()["error"]); assertTrue("PKCE" in r.locationParams()["error_description"]!!)
            val pair = Pkce.generate()
            val ok = Http().authorize(authorizeUrl(idp, client = "spa", challenge = pair.challenge))
            val tok = Http(false).post(idp.endpoints.token, tokenForm(ok.locationParams()["code"]!!, pair.verifier, client = "spa"))
            assertEquals(200, tok.status, tok.body)
        }
    }

    @Test fun authorizeErrorsRedirectBack() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val url = Resp.withQuery(idp.endpoints.authorization, listOf("response_type" to "token", "client_id" to "web", "redirect_uri" to "http://127.0.0.1:5555/callback", "state" to "s"))
            assertEquals("unsupported_response_type", Http().get(url).locationParams()["error"])
            val badMethod = Http().get(authorizeUrl(idp, challenge = Pkce.generate().challenge, method = "S512"))
            assertEquals("invalid_request", badMethod.locationParams()["error"])
        }
    }

    @Test fun promptNoneNeedsASessionAndPromptLoginForcesReauth() = suspendTest {
        MockIdp.start(Fx.config(autoApprove = false)).use { idp ->
            val http = Http()
            val none = http.get(authorizeUrl(idp, extra = listOf("prompt" to "none")))
            assertEquals("login_required", none.locationParams()["error"])
            // sign in once; the session cookie then gives silent SSO
            assertEquals(302, http.authorize(authorizeUrl(idp)).status)
            val silent = http.get(authorizeUrl(idp, extra = listOf("prompt" to "none")))
            assertEquals(302, silent.status); assertNotNull(silent.locationParams()["code"])
            val forced = http.get(authorizeUrl(idp, extra = listOf("prompt" to "login")))
            assertEquals(200, forced.status)
            // max_age=0 also demands a fresh login
            Thread.sleep(1100)
            assertEquals(200, http.get(authorizeUrl(idp, extra = listOf("max_age" to "0"))).status)
        }
    }

    @Test fun autoApproveHonoursLoginHint() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val r = Http().get(authorizeUrl(idp, extra = listOf("login_hint" to "bob")))
            val tok = Http(false).post(idp.endpoints.token, tokenForm(r.locationParams()["code"]!!, null), basic("web", Fx.WEB_SECRET))
            assertEquals("user-bob", claimsOf(tok.str("access_token")!!).subject)
        }
    }

    @Test fun loopbackRedirectMatchesAnyPortButNothingElse() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            assertEquals(302, Http().get(authorizeUrl(idp, redirect = "http://127.0.0.1:9/callback")).status)
            assertEquals(400, Http().get(authorizeUrl(idp, redirect = "http://127.0.0.1:9/other")).status)
            assertEquals(400, Http().get(authorizeUrl(idp, redirect = "https://127.0.0.1:9/callback")).status)
        }
    }

    @Test fun clientScopeRestrictionYieldsInvalidScope() = suspendTest {
        val cfg = Fx.config { it.copy(clients = it.clients + IdpClient("narrow", "n", redirectUris = listOf("http://127.0.0.1/callback"), scopes = listOf("openid"))) }
        MockIdp.start(cfg).use { idp ->
            val r = Http().get(authorizeUrl(idp, client = "narrow", scope = "openid admin"))
            assertEquals("invalid_scope", r.locationParams()["error"])
        }
    }
}
