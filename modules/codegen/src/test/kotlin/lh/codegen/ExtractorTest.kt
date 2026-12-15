package lh.codegen

import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class ExtractorTest {
    private val def = Fixtures.definition

    @Test
    fun extractsClientsGrantsScopesAndOperations(): Unit {
        assertEquals("https://idp.example.com/realms/demo", def.issuer)
        assertEquals("orders-api", def.audience)
        assertEquals(listOf("authorization_code", "client_credentials"), def.grants)
        assertEquals(listOf("batch", "orders-web"), def.clients.map { it.id })
        val web = def.clients.single { it.id == "orders-web" }
        assertEquals("client_secret_basic", web.authMethod)
        assertTrue(web.pkce)
        assertEquals(listOf("http://127.0.0.1:8765/callback"), web.redirectUris)
        assertEquals(listOf("openid", "orders.read", "orders.write"), web.scopes)
        // identity scopes are not API permissions
        assertEquals(listOf("jobs.run", "orders.read", "orders.write"), def.scopes.map { it.name })
        assertEquals(
            listOf("GET /health", "POST /jobs", "GET /orders", "POST /orders", "GET /orders/{id}"),
            def.operations.map { "${it.method} ${it.path}" },
        )
        assertTrue(def.operations.single { it.path == "/health" }.public)
        assertEquals(listOf("orders.write"), def.operations.single { it.method == "POST" && it.path == "/orders" }.scopes)
        assertFalse("openid" in def.operations.single { it.method == "GET" && it.path == "/orders" }.scopes)
    }

    @Test
    fun secretsNeverReachTheDefinition(): Unit {
        val yaml = def.toYaml()
        assertFalse(Fixtures.SECRET in yaml)
        assertFalse("client_secret" in yaml.lowercase().replace("client_secret_basic", "").replace("client_secret_post", ""))
    }

    @Test
    fun yamlRoundTripsAndIsDeterministic(): Unit {
        val yaml = def.toYaml()
        assertEquals(def, OAuthDefinition.fromYaml(yaml))
        assertEquals(yaml, DefinitionExtractor.fromRequests("orders", Fixtures.requests().reversed(), variables = mapOf("baseUrl" to "https://api.example.com")).definition.toYaml())
        assertTrue(yaml.endsWith("\n") && !yaml.endsWith("\n\n"))
        Golden.check("definition/orders.oauth.definition.yaml", yaml)
        Golden.check("definition/export-api.oauth.definition.yaml", Fixtures.m2m.toYaml())
    }

    @Test
    fun inheritedAuthComesFromTheCollection(): Unit {
        val r = Request(name = "x", http = HttpSpec(method = "GET", url = "https://a.test/things/:id"), auth = AuthSpec.Inherit)
        val none = DefinitionExtractor.fromRequests("c", listOf(r))
        assertTrue(none.definition.clients.isEmpty())
        assertTrue(none.diagnostics.any { "no OAuth2" in it })
        val inherited = DefinitionExtractor.fromRequests("c", listOf(r), inheritedAuth = Fixtures.oauth("scope" to "things.read"))
        assertEquals(listOf("/things/{id}"), inherited.definition.operations.map { it.path })
        assertEquals(listOf("things.read"), inherited.definition.operations.single().scopes)
    }

    @Test
    fun unresolvedVariablesAreReported(): Unit {
        val r = Request(name = "x", http = HttpSpec(url = "https://a.test/x"), auth = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to "{{tokenUrl}}", "client_id" to "c")))
        val res = DefinitionExtractor.fromRequests("c", listOf(r))
        assertTrue(res.diagnostics.any { "unresolved variable" in it && "access_token_url" in it })
        assertEquals("c", res.definition.clients.single().clientId)
        val ok = DefinitionExtractor.fromRequests("c", listOf(r), variables = mapOf("tokenUrl" to "https://idp/token"))
        assertEquals("https://idp/token", ok.definition.tokenUrl)
        assertTrue(ok.diagnostics.isEmpty())
    }

    @Test
    fun grantsAreNormalized(): Unit {
        assertEquals("authorization_code", normalizeGrant("Authorization-Code"))
        assertEquals("device_code", normalizeGrant("urn:ietf:params:oauth:grant_type:device_code"))
        assertEquals("password", normalizeGrant("ROPC"))
        assertEquals(null, normalizeGrant(""))
        // a config without grant_type but with an authorization_url means authorization code
        val r = Request(name = "x", http = HttpSpec(url = "https://a.test/x"), auth = AuthSpec.OAuth2(mapOf("authorization_url" to "https://i/a", "access_token_url" to "https://i/t", "client_id" to "c")))
        assertEquals(listOf("authorization_code"), DefinitionExtractor.fromRequests("c", listOf(r)).definition.grants)
    }

    @Test
    fun pathsAreNormalized(): Unit {
        assertEquals("/orders/{id}", DefinitionExtractor.pathOf("{{baseUrl}}/orders/:id?x=1#frag"))
        assertEquals("/a/b", DefinitionExtractor.pathOf("https://h.test:8443/a/b/"))
        assertEquals("/", DefinitionExtractor.pathOf("https://h.test"))
        assertEquals("/users/{userId}/x", DefinitionExtractor.pathOf("/users/{{userId}}/x"))
    }

    @Test
    fun openApiSecurityIsMerged(): Unit {
        val spec = """
            openapi: 3.0.3
            info: {title: t, version: "1"}
            security:
              - oauth: [read]
            components:
              securitySchemes:
                oauth:
                  type: oauth2
                  flows:
                    authorizationCode:
                      authorizationUrl: https://idp.test/auth
                      tokenUrl: https://idp.test/token
                      scopes:
                        read: Read things
                        write: Write things
                    clientCredentials:
                      tokenUrl: https://idp.test/token
                      scopes: {}
            paths:
              /things:
                get: {operationId: listThings}
                post:
                  operationId: addThing
                  security:
                    - oauth: [write]
              /status:
                get:
                  operationId: status
                  security: []
        """.trimIndent()
        val merged = DefinitionExtractor.mergeOpenApi(OAuthDefinition(name = "t"), spec).definition
        assertEquals(listOf("authorization_code", "client_credentials"), merged.grants)
        assertEquals("https://idp.test/token", merged.tokenUrl)
        assertEquals(listOf("read" to "Read things", "write" to "Write things"), merged.scopes.map { it.name to it.description })
        val ops = merged.operations.associateBy { "${it.method} ${it.path}" }
        assertEquals(listOf("read"), ops.getValue("GET /things").scopes)
        assertEquals(listOf("write"), ops.getValue("POST /things").scopes)
        assertTrue(ops.getValue("GET /status").public)
        assertTrue(DefinitionExtractor.mergeOpenApi(OAuthDefinition(name = "t"), "::: not a doc [").diagnostics.isNotEmpty())
    }
}
