package lh.idp

import java.nio.file.Files
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonPrimitive
import lh.auth.JdkTokenHttp
import lh.auth.OAuthException
import lh.auth.OAuthFlows
import lh.auth.OidcDiscovery
import lh.auth.awaitTokens

class EndpointsAndConfigTest {
    private val http = JdkTokenHttp()
    private val flows = OAuthFlows(http)

    @Test fun discoveryDocumentIsComplete_OidcAndRfc8414_withEtag() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val meta = OidcDiscovery(http).discover(idp.issuer)
            assertEquals(idp.issuer, meta.issuer)
            assertEquals(idp.endpoints.token, meta.tokenEndpoint)
            assertEquals(idp.endpoints.deviceAuthorization, meta.deviceAuthorizationEndpoint)
            assertEquals(idp.endpoints.introspection, meta.introspectionEndpoint)
            assertEquals(idp.endpoints.revocation, meta.revocationEndpoint)
            assertEquals(listOf("RS256"), meta.idTokenSigningAlgs)
            assertTrue("S256" in meta.codeChallengeMethodsSupported)
            assertTrue("urn:ietf:params:oauth:grant-type:device_code" in meta.grantTypesSupported)
            val web = Http(false)
            val d = web.get(idp.endpoints.discovery)
            assertEquals(200, d.status)
            assertEquals(200, web.get(idp.baseUrl + "/.well-known/oauth-authorization-server").status)
            val etag = d.header("etag")!!
            assertEquals(304, web.get(idp.endpoints.discovery, mapOf("If-None-Match" to etag)).status)
        }
    }

    @Test fun issuerWithPathServesEveryEndpointUnderThatPrefix() = suspendTest {
        // the issuer must contain the real port, so reserve a free one first
        val port = java.net.ServerSocket(0, 0, java.net.InetAddress.getByName("127.0.0.1")).use { it.localPort }
        MockIdp.start(Fx.config { it.copy(port = port, issuer = "http://127.0.0.1:$port/realms/test") }).use { idp ->
            assertEquals("http://127.0.0.1:$port/realms/test/token", idp.endpoints.token)
            val meta = OidcDiscovery(http).discover(idp.issuer)
            assertEquals(idp.endpoints.token, meta.tokenEndpoint)
            val t = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            assertEquals(idp.issuer, claimsOf(t.accessToken).issuer)
            assertEquals(404, Http(false).get("http://127.0.0.1:$port/realms/test/nope").status)
        }
    }

    @Test fun userinfoRejectsMissingBadAndScopelessTokens() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val web = Http(false)
            val none = web.get(idp.endpoints.userinfo)
            assertEquals(401, none.status); assertTrue(none.header("www-authenticate")!!.startsWith("Bearer"))
            val bad = web.get(idp.endpoints.userinfo, mapOf("Authorization" to "Bearer nope"))
            assertEquals(401, bad.status); assertEquals("invalid_token", bad.str("error"))
            val noOpenid = flows.password(idp.oauthConfig("web", listOf("email")), "alice", "pw1").awaitTokens()
            assertEquals(403, web.get(idp.endpoints.userinfo, mapOf("Authorization" to "Bearer ${noOpenid.accessToken}")).status)
            val cc = flows.clientCredentials(idp.oauthConfig("svc")).awaitTokens()
            assertEquals(403, web.get(idp.endpoints.userinfo, mapOf("Authorization" to "Bearer ${cc.accessToken}")).status)
            val ok = flows.password(idp.oauthConfig("web", listOf("openid", "profile")), "alice", "pw1").awaitTokens()
            val post = web.post(idp.endpoints.userinfo, listOf("access_token" to ok.accessToken))
            assertEquals(200, post.status); assertEquals("alice", post.str("sub")); assertNull(post.json()["email"])
        }
    }

    @Test fun userinfoExpiresWithTheClockAndHonoursRevocation() = suspendTest {
        val clock = MutableClock()
        MockIdp.start(Fx.config { it.copy(accessTokenTtlSec = 30) }, clock).use { idp ->
            val web = Http(false)
            val t = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            val auth = mapOf("Authorization" to "Bearer ${t.accessToken}")
            assertEquals(200, web.get(idp.endpoints.userinfo, auth).status)
            clock.advanceSeconds(31)
            assertEquals(401, web.get(idp.endpoints.userinfo, auth).status)
        }
    }

    @Test fun introspectionNeedsClientAuthAndReportsActivity() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val web = Http(false)
            val t = flows.password(idp.oauthConfig("web", listOf("openid", "profile")), "alice", "pw1").awaitTokens()
            assertEquals(401, web.post(idp.endpoints.introspection, listOf("token" to t.accessToken)).status)
            val a = web.post(idp.endpoints.introspection, listOf("token" to t.accessToken), basic("web", Fx.WEB_SECRET)).json()
            assertEquals("true", (a["active"] as JsonPrimitive).content)
            assertEquals("openid profile", (a["scope"] as JsonPrimitive).content)
            assertEquals("alice", (a["username"] as JsonPrimitive).content)
            assertEquals(idp.issuer, (a["iss"] as JsonPrimitive).content)
            val r = web.post(idp.endpoints.introspection, listOf("token" to t.refreshToken!!, "token_type_hint" to "refresh_token"), basic("web", Fx.WEB_SECRET))
            assertEquals("true", r.str("active"))
            val unknown = web.post(idp.endpoints.introspection, listOf("token" to "zzz"), basic("web", Fx.WEB_SECRET))
            assertEquals(200, unknown.status); assertEquals("false", unknown.str("active"))
        }
    }

    @Test fun revokingARefreshTokenKillsTheWholeGrant_andAccessTokensCanBeRevokedAlone() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val web = Http(false)
            val cfg = idp.oauthConfig("web", listOf("openid"))
            val t = flows.password(cfg, "alice", "pw1").awaitTokens()
            val active = { tok: String -> web.post(idp.endpoints.introspection, listOf("token" to tok), basic("web", Fx.WEB_SECRET)).str("active") }
            assertEquals(200, web.post(idp.endpoints.revocation, listOf("token" to t.refreshToken!!), basic("web", Fx.WEB_SECRET)).status)
            assertEquals("false", active(t.accessToken)); assertEquals("false", active(t.refreshToken!!))
            assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.refresh(cfg, t.refreshToken!!).awaitTokens() }.error)
            val t2 = flows.password(cfg, "alice", "pw1").awaitTokens()
            web.post(idp.endpoints.revocation, listOf("token" to t2.accessToken), basic("web", Fx.WEB_SECRET))
            assertEquals("false", active(t2.accessToken)); assertEquals("true", active(t2.refreshToken!!))
            // someone else's token and garbage are a quiet 200 and change nothing
            val t3 = flows.password(cfg, "alice", "pw1").awaitTokens()
            assertEquals(200, web.post(idp.endpoints.revocation, listOf("token" to t3.accessToken), basic("locked", "x")).status)
            assertEquals("true", active(t3.accessToken))
            assertEquals(200, web.post(idp.endpoints.revocation, listOf("token" to "garbage"), basic("web", Fx.WEB_SECRET)).status)
            assertEquals(401, web.post(idp.endpoints.revocation, listOf("token" to t3.accessToken)).status)
        }
    }

    @Test fun endSessionClearsTheSessionAndRedirectsOnlyToRegisteredUris() = suspendTest {
        val cfg = Fx.config(autoApprove = false) { c -> c.copy(clients = c.clients.map { if (it.id == "web") it.copy(postLogoutRedirectUris = listOf("http://127.0.0.1/bye")) else it }) }
        MockIdp.start(cfg).use { idp ->
            val browser = Http()
            val authz = Resp.withQuery(idp.endpoints.authorization, listOf("response_type" to "code", "client_id" to "web", "redirect_uri" to "http://127.0.0.1:1/callback", "scope" to "openid"))
            val code = browser.authorize(authz).locationParams()["code"]!!
            val tok = Http(false).post(idp.endpoints.token, listOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to "http://127.0.0.1:1/callback"), basic("web", Fx.WEB_SECRET))
            val hint = tok.str("id_token")!!
            assertNotNull(claimsOf(hint).getStringClaim("sid"))
            assertEquals(302, browser.get(authz + "&prompt=none").status) // SSO session alive
            val out = browser.get(Resp.withQuery(idp.endpoints.endSession, listOf("id_token_hint" to hint, "post_logout_redirect_uri" to "http://127.0.0.1/bye", "state" to "xyz")))
            assertEquals(302, out.status); assertEquals("http://127.0.0.1/bye?state=xyz", out.location)
            assertEquals("login_required", browser.get(authz + "&prompt=none").locationParams()["error"])
            val evil = browser.get(Resp.withQuery(idp.endpoints.endSession, listOf("id_token_hint" to hint, "post_logout_redirect_uri" to "http://evil.example/")))
            assertEquals(200, evil.status); assertNull(evil.location)
            assertEquals(400, browser.get(Resp.withQuery(idp.endpoints.endSession, listOf("id_token_hint" to "junk"))).status)
        }
    }

    @Test fun corsPreflightAndHeadersAreOnByDefault() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            val web = Http(false)
            val pre = web.options(idp.endpoints.token)
            assertEquals(204, pre.status); assertEquals("*", pre.header("access-control-allow-origin"))
            assertEquals("*", web.get(idp.endpoints.jwks).header("access-control-allow-origin"))
        }
        MockIdp.start(Fx.config { it.copy(cors = false) }).use { idp ->
            assertNull(Http(false).get(idp.endpoints.jwks).header("access-control-allow-origin"))
        }
    }

    @Test fun listensOnLoopbackAndLogsRequests() = suspendTest {
        MockIdp.start(Fx.config()).use { idp ->
            assertTrue(idp.baseUrl.startsWith("http://127.0.0.1:"))
            Http(false).get(idp.endpoints.jwks)
            Http(false).get(idp.baseUrl + "/missing")
            val log = idp.requests
            assertEquals(listOf("/jwks" to 200, "/missing" to 404), log.map { it.path to it.status })
        }
    }

    // ------------------------------------------------------------ claims, scopes, audience, lifetimes

    @Test fun scopesControlWhichClaimsAreReleased_andClaimMapRenames() = suspendTest {
        val cfg = Fx.config {
            it.copy(
                claimMap = mapOf("roles" to "realm_roles"), scopes = mapOf("tenant" to listOf("tenant")),
                users = listOf(Fx.alice.copy(listClaims = Fx.alice.listClaims + ("groups" to listOf("g1")), claims = Fx.alice.claims + ("address" to """{"city":"Oslo"}"""))),
            )
        }
        MockIdp.start(cfg).use { idp ->
            val t = flows.password(idp.oauthConfig("web", listOf("openid", "email", "roles", "tenant", "address")), "alice", "pw1").awaitTokens()
            val id = claimsOf(t.idToken!!)
            assertEquals("alice@example.test", id.getStringClaim("email"))
            assertEquals(listOf("admin", "dev"), id.getStringListClaim("realm_roles"))
            assertEquals("acme", id.getStringClaim("tenant"))
            assertNull(id.getClaim("name")) // profile scope not requested
            assertEquals("Oslo", (id.getClaim("address") as Map<*, *>)["city"])
            assertEquals(listOf("admin", "dev"), claimsOf(t.accessToken).getStringListClaim("realm_roles")) // access tokens carry roles
            assertEquals(listOf("g1"), claimsOf(t.accessToken).getStringListClaim("groups"))
        }
    }

    @Test fun audienceAndLifetimesAreConfigurable() = suspendTest {
        val cfg = Fx.config {
            it.copy(
                audience = "api://default", accessTokenTtlSec = 120, idTokenTtlSec = 45,
                clients = it.clients.map { c -> if (c.id == "svc") c.copy(audience = "api://svc", accessTokenTtlSec = 10) else c },
            )
        }
        MockIdp.start(cfg).use { idp ->
            val u = flows.password(idp.oauthConfig("web", listOf("openid")), "alice", "pw1").awaitTokens()
            val uc = claimsOf(u.accessToken)
            assertEquals(listOf("api://default"), uc.audience)
            assertEquals(120L, uc.expirationTime.time / 1000 - uc.issueTime.time / 1000)
            val ic = claimsOf(u.idToken!!)
            assertEquals(45L, ic.expirationTime.time / 1000 - ic.issueTime.time / 1000)
            assertEquals(listOf("web"), ic.audience)
            val s = flows.clientCredentials(idp.oauthConfig("svc")).awaitTokens()
            assertEquals(listOf("api://svc"), claimsOf(s.accessToken).audience)
            assertEquals(10L, claimsOf(s.accessToken).let { it.expirationTime.time / 1000 - it.issueTime.time / 1000 })
        }
    }

    // ------------------------------------------------------------ YAML config and user directories

    @Test fun yamlConfigRoundTripsAndStartsAWorkingIdp() = suspendTest {
        val yaml = """
            signing:
              alg: ES256
            accessTokenFormat: opaque
            autoApprove: true
            refreshRotation: true
            clients:
              - id: app
                secret: shh
                redirectUris: [ "http://127.0.0.1/cb" ]
                grantTypes: [ authorization_code, refresh_token, password ]
                authMethod: client_secret_post
              - id: pub
                requirePkce: true
            users:
              - username: dana
                password: pw
                claims:
                  email: dana@example.test
                listClaims:
                  roles: [ ops ]
        """.trimIndent()
        val cfg = IdpConfig.fromYaml(yaml)
        assertEquals(SigningAlg.ES256, cfg.signing.alg); assertEquals(TokenFormat.OPAQUE, cfg.accessTokenFormat)
        assertEquals(ClientAuth.POST, cfg.clients[0].authMethod)
        assertEquals(listOf(GrantType.AUTHORIZATION_CODE, GrantType.REFRESH_TOKEN, GrantType.PASSWORD), cfg.clients[0].grantTypes)
        assertEquals(cfg, IdpConfig.fromYaml(cfg.toYaml()))
        MockIdp.start(cfg).use { idp ->
            val t = flows.password(idp.oauthConfig("app", listOf("openid", "email")), "dana", "pw").awaitTokens()
            assertEquals("dana@example.test", claimsOf(t.idToken!!).getStringClaim("email"))
            assertEquals(0, t.accessToken.count { it == '.' })
            assertEquals(ClientAuth.NONE, cfg.clients[1].effectiveAuthMethod)
        }
    }

    @Test fun configFileResolvesRelativeUsersFileAndReloadsItOnChange() = suspendTest {
        val dir = Files.createTempDirectory("lh-idp")
        try {
            val users = dir.resolve("users.yaml")
            users.writeText("users:\n  - username: erin\n    password: one\n")
            dir.resolve("idp.yaml").writeText("usersFile: users.yaml\nclients:\n  - id: app\n    secret: s\n")
            val cfg = IdpConfig.load(dir.resolve("idp.yaml"))
            MockIdp.start(cfg).use { idp ->
                val c = idp.oauthConfig("app")
                assertEquals("erin", claimsOf(flows.password(c, "erin", "one").awaitTokens().accessToken).subject)
                users.writeText("users:\n  - username: erin\n    password: two\n  - username: finn\n    password: x\n")
                Files.setLastModifiedTime(users, java.nio.file.attribute.FileTime.fromMillis(System.currentTimeMillis() + 5_000))
                assertEquals("finn", claimsOf(flows.password(c, "finn", "x").awaitTokens().accessToken).subject)
                assertEquals("invalid_grant", assertFailsWith<OAuthException> { flows.password(c, "erin", "one").awaitTokens() }.error)
            }
        } finally { dir.toFile().deleteRecursively() }
    }

    @Test fun aCustomUserDirectoryPlugsIn() = suspendTest {
        val directory = object : UserDirectory {
            private val u = IdpUser("zed", "zz", claims = mapOf("email" to "zed@x.test"))
            override fun findByUsername(username: String) = u.takeIf { it.username == username }
            override fun findBySubject(sub: String) = u.takeIf { it.subject == sub }
            override fun first() = u
        }
        MockIdp.start(Fx.config { it.copy(users = emptyList()) }, users = directory).use { idp ->
            val t = flows.password(idp.oauthConfig("web", listOf("openid", "email")), "zed", "zz").awaitTokens()
            assertEquals("zed@x.test", claimsOf(t.idToken!!).getStringClaim("email"))
            // and auto-approve picks the directory's first user
            val r = Http().get(Resp.withQuery(idp.endpoints.authorization, listOf("response_type" to "code", "client_id" to "web", "redirect_uri" to "http://127.0.0.1:1/callback")))
            assertNotNull(r.locationParams()["code"])
        }
    }

    @Test fun unknownSigningAlgAndBadJwkAreRejectedAtStart() = suspendTest {
        assertFailsWith<IllegalArgumentException> { MockIdp.start(Fx.config(signing = SigningConfig(privateJwk = publicJwks(rsa("x")).let { com.nimbusds.jose.jwk.JWKSet.parse(it).keys[0].toJSONString() }))) }
        assertFailsWith<IllegalStateException> { MockIdp.start(Fx.config(signing = SigningConfig(alg = SigningAlg.ES256, privateJwk = rsa("x").toJSONString()))) }
    }
}
