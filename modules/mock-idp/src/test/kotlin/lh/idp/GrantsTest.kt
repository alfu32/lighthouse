package lh.idp

import com.nimbusds.jose.JWSAlgorithm
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.flow.toList
import lh.auth.ClientAuthMethod
import lh.auth.FlowEvent
import lh.auth.IdTokenValidator
import lh.auth.JdkTokenHttp
import lh.auth.Jwt
import lh.auth.JwtKey
import lh.auth.JwksCache
import lh.auth.OAuthException
import lh.auth.OAuthFlows
import lh.auth.Sleeper
import lh.auth.awaitTokens

/** Every non-interactive grant, driven by core-auth's `OAuthFlows`, plus the client authentication methods. */
class GrantsTest {
    private val http = JdkTokenHttp()
    private val flows = OAuthFlows(http)

    @Test fun clientCredentialsWithPostAuthCarriesClientClaims() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val t = flows.clientCredentials(idp.oauthConfig("svc", listOf("read"))).awaitTokens()
            val c = claimsOf(t.accessToken)
            assertEquals("svc", c.subject); assertEquals("acme", c.getStringClaim("tenant")); assertEquals("read", c.getStringClaim("scope"))
            assertEquals("at+jwt", com.nimbusds.jwt.SignedJWT.parse(t.accessToken).header.type.type)
            assertNull(t.refreshToken); assertNull(t.idToken)
            assertEquals("read", t.scope)
        }
    }

    @Test fun clientCredentialsRejectsDisallowedScopeAndPublicClients() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val e = assertFailsWith<OAuthException> { flows.clientCredentials(idp.oauthConfig("svc", listOf("admin"))).awaitTokens() }
            assertEquals("invalid_scope", e.error)
            val pub = assertFailsWith<OAuthException> { flows.clientCredentials(idp.oauthConfig("spa")).awaitTokens() }
            assertTrue(pub.error in setOf("unauthorized_client", "invalid_client"), pub.error)
            val locked = assertFailsWith<OAuthException> { flows.password(idp.oauthConfig("locked"), "alice", "pw1").awaitTokens() }
            assertEquals("unauthorized_client", locked.error)
        }
    }

    @Test fun passwordGrantIssuesTokensAndRejectsBadCredentials() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val t = flows.password(idp.oauthConfig("web", listOf("openid", "email")), "alice", "pw1").awaitTokens()
            assertEquals("alice", claimsOf(t.accessToken).subject)
            assertEquals("alice@example.test", claimsOf(t.idToken!!).getStringClaim("email"))
            for ((u, p) in listOf("alice" to "bad", "nobody" to "x")) {
                assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.password(idp.oauthConfig("web"), u, p).awaitTokens() }.error)
            }
            val disabled = Fx.config { it.copy(users = it.users + IdpUser("carol", "pw", disabled = true)) }
            MockIdp.start(disabled).use { other ->
                assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.password(other.oauthConfig("web"), "carol", "pw").awaitTokens() }.error)
            }
        }
    }

    @Test fun refreshWithoutRotationKeepsTheSameRefreshToken() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val cfg = idp.oauthConfig("web", listOf("openid"))
            val t = flows.password(cfg, "alice", "pw1").awaitTokens()
            val r1 = flows.refresh(cfg, t.refreshToken!!).awaitTokens()
            val r2 = flows.refresh(cfg, t.refreshToken!!).awaitTokens()
            assertEquals(t.refreshToken, r1.refreshToken); assertEquals(t.refreshToken, r2.refreshToken)
            assertNotEquals(t.accessToken, r1.accessToken)
            assertNotNull(r1.idToken)
        }
    }

    @Test fun refreshRotationIssuesNewTokenAndDetectsReuse() = suspendTest {
        MockIdp.start(Fx.config(refreshRotation = true)).use { idp ->
            val cfg = idp.oauthConfig("web", listOf("openid"))
            val t = flows.password(cfg, "alice", "pw1").awaitTokens()
            val r1 = flows.refresh(cfg, t.refreshToken!!).awaitTokens()
            assertNotEquals(t.refreshToken, r1.refreshToken)
            // replaying the rotated-out token is an attack signal: it fails and kills the family
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.refresh(cfg, t.refreshToken!!).awaitTokens() }.error)
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.refresh(cfg, r1.refreshToken!!).awaitTokens() }.error)
        }
    }

    @Test fun refreshCannotWidenScopeOrCrossClients() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val t = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            val wider = assertFailsWith<OAuthException> { flows.refresh(idp.oauthConfig("web", listOf("openid", "email")), t.refreshToken!!).awaitTokens() }
            assertEquals("invalid_scope", wider.error)
            val other = idp.oauthConfig("csj").copy(client = lh.auth.ClientCredentials("csj", Fx.CSJ_SECRET, ClientAuthMethod.CLIENT_SECRET_POST))
            // csj is registered for client_secret_jwt, so POST auth fails before the token is even looked at
            assertEquals("invalid_client", assertFailsWith<OAuthException> { flows.refresh(other, t.refreshToken!!).awaitTokens() }.error)
        }
    }

    @Test fun expiredRefreshTokenIsRejected() = suspendTest {
        val clock = MutableClock()
        MockIdp.start(Fx.config { it.copy(refreshTokenTtlSec = 10) }, clock).use { idp ->
            val cfg = idp.oauthConfig("web")
            val t = flows.password(cfg, "alice", "pw1").awaitTokens()
            clock.advanceSeconds(11)
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.refresh(cfg, t.refreshToken!!).awaitTokens() }.error)
        }
    }

    // ------------------------------------------------------------ device (RFC 8628)

    @Test fun deviceFlowPendingThenApproved() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val sleeps = AtomicInteger()
            val sleeper = Sleeper {
                if (sleeps.incrementAndGet() == 2) assertTrue(idp.devices().all { d -> idp.approveDevice(d.userCode, "alice") })
            }
            val events = OAuthFlows(http, sleeper = sleeper).deviceAuthorization(idp.oauthConfig("tv", listOf("openid"))).toList()
            val prompt = events.filterIsInstance<FlowEvent.DevicePrompt>().single()
            assertTrue(prompt.verificationUri.endsWith("/device")); assertEquals(8 + 1, prompt.userCode.length)
            assertEquals(2, events.filterIsInstance<FlowEvent.Polling>().size) // pending once, then approved
            val tokens = (events.last() as FlowEvent.Completed).tokens
            assertEquals("alice", claimsOf(tokens.accessToken).subject)
            assertNotNull(tokens.idToken)
        }
    }

    @Test fun deviceFlowDenied() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val sleeper = Sleeper { idp.devices().forEach { idp.denyDevice(it.userCode) } }
            val e = assertFailsWith<OAuthException> { OAuthFlows(http, sleeper = sleeper).deviceAuthorization(idp.oauthConfig("tv")).toList() }
            assertEquals("access_denied", e.error)
        }
    }

    @Test fun deviceFlowAutoApprovesAfterNPolls() = suspendTest {
        MockIdp.start(Fx.config { it.copy(deviceApproveAfterPolls = 2) }).use { idp ->
            val polls = OAuthFlows(http, sleeper = Sleeper { }).deviceAuthorization(idp.oauthConfig("tv")).toList().filterIsInstance<FlowEvent.Polling>()
            assertEquals(3, polls.size)
        }
    }

    @Test fun devicePollingTooFastGetsSlowDownAndTheCodeExpires() = suspendTest {
        val clock = MutableClock()
        MockIdp.start(Fx.config(), clock).use { idp ->
            val web = Http(false)
            val dev = web.post(idp.endpoints.deviceAuthorization, listOf("client_id" to "tv"))
            assertEquals(200, dev.status, dev.body)
            val poll = listOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to dev.str("device_code")!!, "client_id" to "tv")
            assertEquals("authorization_pending", web.post(idp.endpoints.token, poll).str("error"))
            assertEquals("slow_down", web.post(idp.endpoints.token, poll).str("error"))
            clock.advanceSeconds(601)
            assertEquals("expired_token", web.post(idp.endpoints.token, poll).str("error"))
        }
    }

    @Test fun verificationPageApprovesWithCredentialsAndRejectsUnknownCodes() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val web = Http(false)
            val dev = web.post(idp.endpoints.deviceAuthorization, listOf("client_id" to "tv"))
            val page = web.get(dev.str("verification_uri_complete")!!)
            assertEquals(200, page.status); assertTrue(dev.str("user_code")!! in page.body)
            val bad = web.post(idp.endpoints.deviceVerification, listOf("user_code" to "ZZZZ-ZZZZ", "username" to "alice", "password" to "pw1", "action" to "approve"))
            assertTrue("Unknown or expired code" in bad.body)
            val wrongPw = web.post(idp.endpoints.deviceVerification, listOf("user_code" to dev.str("user_code")!!, "username" to "alice", "password" to "x", "action" to "approve"))
            assertTrue("Invalid username or password" in wrongPw.body)
            val ok = web.post(idp.endpoints.deviceVerification, listOf("user_code" to dev.str("user_code")!!.lowercase(), "username" to "alice", "password" to "pw1", "action" to "approve"))
            assertTrue("Device approved" in ok.body)
            val tok = web.post(idp.endpoints.token, listOf("grant_type" to "urn:ietf:params:oauth:grant-type:device_code", "device_code" to dev.str("device_code")!!, "client_id" to "tv"))
            assertEquals(200, tok.status, tok.body)
        }
    }

    // ------------------------------------------------------------ jwt-bearer / token exchange

    private fun assertion(iss: String = "partner", sub: String = "alice", aud: String, key: com.nimbusds.jose.jwk.RSAKey = Fx.partnerKey) =
        Jwt.sign(JWSAlgorithm.RS256, JwtKey.Rsa(key.toRSAPrivateKey()), Jwt.standardClaims(iss, sub, aud), key.keyID)

    @Test fun jwtBearerFromTrustedIssuer() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val cfg = idp.oauthConfig("web", listOf("read"))
            val t = flows.jwtBearer(cfg, assertion(aud = idp.endpoints.token)).awaitTokens()
            assertEquals("alice", claimsOf(t.accessToken).subject)
            // anonymous (no client auth at all) is allowed for this grant
            val anon = Http(false).post(idp.endpoints.token, listOf("grant_type" to "urn:ietf:params:oauth:grant-type:jwt-bearer", "assertion" to assertion(sub = "bob", aud = idp.issuer)))
            assertEquals(200, anon.status, anon.body); assertEquals("user-bob", claimsOf(anon.str("access_token")!!).subject)
        }
    }

    @Test fun jwtBearerRejectsForgeriesAndReplays() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val cfg = idp.oauthConfig("web")
            val forged = assertion(key = rsa("partner-1"), aud = idp.endpoints.token) // same kid, different key
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.jwtBearer(cfg, forged).awaitTokens() }.error)
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.jwtBearer(cfg, assertion(iss = "stranger", aud = idp.endpoints.token)).awaitTokens() }.error)
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.jwtBearer(cfg, assertion(aud = "https://elsewhere.example")).awaitTokens() }.error)
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.jwtBearer(cfg, assertion(sub = "ghost", aud = idp.endpoints.token)).awaitTokens() }.error)
            val once = assertion(aud = idp.endpoints.token)
            flows.jwtBearer(cfg, once).awaitTokens()
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.jwtBearer(cfg, once).awaitTokens() }.error)
            val clock = MutableClock()
            MockIdp.start(Fx.config(), clock).use { timed ->
                val a = assertion(aud = timed.endpoints.token)
                clock.advanceSeconds(3600)
                assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.jwtBearer(timed.oauthConfig("web"), a).awaitTokens() }.error)
            }
        }
    }

    @Test fun tokenExchangeNarrowsScopeAndRecordsTheActor() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val subject = flows.password(idp.oauthConfig("web", listOf("read", "write")), "alice", "pw1").awaitTokens()
            val actor = flows.clientCredentials(idp.oauthConfig("svc", listOf("read"))).awaitTokens()
            val ex = flows.tokenExchange(idp.oauthConfig("svc", listOf("read")), subject.accessToken, actorToken = actor.accessToken).awaitTokens()
            val c = claimsOf(ex.accessToken)
            assertEquals("alice", c.subject); assertEquals("read", c.getStringClaim("scope"))
            assertEquals("svc", (c.getClaim("act") as Map<*, *>)["sub"])
            assertEquals("svc", c.getStringClaim("client_id"))
            val wide = assertFailsWith<OAuthException> { flows.tokenExchange(idp.oauthConfig("svc", listOf("admin")), subject.accessToken).awaitTokens() }
            assertTrue(wide.error == "invalid_scope", wide.error)
            val junk = assertFailsWith<OAuthException> { flows.tokenExchange(idp.oauthConfig("svc"), "not-a-token").awaitTokens() }
            assertEquals("invalid_request", junk.error)
            idp.revokeAll()
            assertEquals("invalid_request", assertFailsWith<OAuthException> { flows.tokenExchange(idp.oauthConfig("svc"), subject.accessToken).awaitTokens() }.error)
        }
    }

    // ------------------------------------------------------------ client authentication

    @Test fun privateKeyJwtAuthenticatesAndRejectsOtherKeys() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val good = idp.oauthConfig("pkj", signingKey = JwtKey.Rsa(Fx.pkjKey.toRSAPrivateKey()), keyId = Fx.pkjKey.keyID)
            assertEquals("pkj", flows.clientCredentials(good).awaitTokens().let { claimsOf(it.accessToken).subject })
            val other = rsa("pkj-1")
            val bad = idp.oauthConfig("pkj", signingKey = JwtKey.Rsa(other.toRSAPrivateKey()), keyId = "pkj-1")
            assertEquals("invalid_client", assertFailsWith<OAuthException> { flows.clientCredentials(bad).awaitTokens() }.error)
        }
    }

    @Test fun clientSecretJwtAuthenticates() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            assertEquals("csj", claimsOf(flows.clientCredentials(idp.oauthConfig("csj")).awaitTokens().accessToken).subject)
            val wrong = idp.oauthConfig("csj").let { it.copy(client = it.client.copy(clientSecret = "z".repeat(40))) }
            assertEquals("invalid_client", assertFailsWith<OAuthException> { flows.clientCredentials(wrong).awaitTokens() }.error)
        }
    }

    @Test fun registeredAuthMethodIsEnforcedStrictly() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val web = Http(false)
            val grant = listOf("grant_type" to "client_credentials")
            // svc is registered for client_secret_post: basic must fail, post must work
            assertEquals("invalid_client", web.post(idp.endpoints.token, grant, basic("svc", Fx.SVC_SECRET)).str("error"))
            assertEquals(200, web.post(idp.endpoints.token, grant + listOf("client_id" to "svc", "client_secret" to Fx.SVC_SECRET)).status)
            // web is basic: post fails; bare client_id gives no proof of identity
            assertEquals("invalid_client", web.post(idp.endpoints.token, grant + listOf("client_id" to "web", "client_secret" to Fx.WEB_SECRET)).str("error"))
            assertEquals("invalid_client", web.post(idp.endpoints.token, grant + listOf("client_id" to "web")).str("error"))
            // two methods at once are refused
            assertEquals("invalid_request", web.post(idp.endpoints.token, grant + listOf("client_secret" to "x"), basic("web", Fx.WEB_SECRET)).str("error"))
            assertEquals("unsupported_grant_type", web.post(idp.endpoints.token, listOf("grant_type" to "implicit"), basic("web", Fx.WEB_SECRET)).str("error"))
            assertEquals("invalid_request", web.post(idp.endpoints.token, emptyList(), basic("web", Fx.WEB_SECRET)).str("error"))
            assertEquals(405, web.get(idp.endpoints.token).status)
        }
    }

    // ------------------------------------------------------------ token formats and keys

    @Test fun opaqueAccessTokensAreIntrospectableOnly() = suspendTest {
        MockIdp.start(Fx.config(format = TokenFormat.OPAQUE)).use { idp ->
            val t = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            assertEquals(0, t.accessToken.count { it == '.' })
            val intro = Http(false).post(idp.endpoints.introspection, listOf("token" to t.accessToken), basic("web", Fx.WEB_SECRET))
            assertEquals("true", intro.str("active")); assertEquals("alice", intro.str("sub")); assertEquals("web", intro.str("client_id"))
            assertEquals("alice", lh.auth.OidcClient.userinfo(http, idp.endpoints.userinfo, t.accessToken)["sub"].let { (it as kotlinx.serialization.json.JsonPrimitive).content })
        }
    }

    @Test fun es256IdTokensValidateAgainstTheJwks() = suspendTest {
        MockIdp.start(Fx.config(signing = SigningConfig(alg = SigningAlg.ES256))).use { idp ->
            val t = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            assertEquals("ES256", com.nimbusds.jwt.SignedJWT.parse(t.idToken).header.algorithm.name)
            val r = IdTokenValidator(JwksCache(http)).validate(t.idToken!!, lh.auth.IdTokenParams(idp.issuer, "web", idp.endpoints.jwks, accessToken = t.accessToken))
            assertTrue(r.valid, r.errors.toString())
        }
    }

    @Test fun hs256TokensUseTheConfiguredSecretAndPublishNoKeys() = suspendTest {
        val secret = "hs256-secret-with-more-than-32-bytes!!"
        MockIdp.start(Fx.config(signing = SigningConfig(alg = SigningAlg.HS256, hmacSecret = secret))).use { idp ->
            val t = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            val r = IdTokenValidator(JwksCache(http), hmacSecret = secret.toByteArray()).validate(t.idToken!!, lh.auth.IdTokenParams(idp.issuer, "web", null))
            assertTrue(r.valid, r.errors.toString())
            assertEquals(0, Http(false).get(idp.endpoints.jwks).json()["keys"].let { (it as kotlinx.serialization.json.JsonArray).size })
        }
    }

    @Test fun configuredPrivateJwkIsUsedAndRotationKeepsOldKeys() = suspendTest {
        val key = rsa("fixed-1")
        MockIdp.start(Fx.config(signing = SigningConfig(privateJwk = key.toJSONString()))).use { idp ->
            val before = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            assertEquals("fixed-1", com.nimbusds.jwt.SignedJWT.parse(before.accessToken).header.keyID)
            val newKid = idp.rotateKeys()
            val after = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            assertEquals(newKid, com.nimbusds.jwt.SignedJWT.parse(after.accessToken).header.keyID)
            val keys = (Http(false).get(idp.endpoints.jwks).json()["keys"] as kotlinx.serialization.json.JsonArray)
            assertEquals(2, keys.size)
            val validator = IdTokenValidator(JwksCache(http))
            for (t in listOf(before, after)) assertTrue(validator.validate(t.idToken!!, lh.auth.IdTokenParams(idp.issuer, "web", idp.endpoints.jwks)).valid)
            assertTrue(Http(false).get(idp.endpoints.jwks).body.contains("\"d\"").not(), "private key material must never be published")
        }
    }
}
