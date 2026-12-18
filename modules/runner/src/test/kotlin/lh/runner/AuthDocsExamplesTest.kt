package lh.runner

import kotlinx.coroutines.runBlocking
import lh.auth.OidcDiscovery
import lh.auth.TokenHttp
import lh.auth.TokenHttpRequest
import lh.auth.TokenHttpResponse
import lh.model.AuthSpec
import lh.model.LhYaml
import lh.model.Request
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Every `type: oauth2` YAML example of docs/auth.md decodes into a request and resolves with the real key mapper. */
class AuthDocsExamplesTest {
    private val docs = generateSequence(File("").absoluteFile) { it.parentFile }.map { File(it, "docs/auth.md") }.first { it.isFile }

    /** The keys the mapper reads (see [OAuthConfigMapper]); a typo in a documented example would silently do nothing otherwise. */
    private val known = setOf(
        "grant_type", "access_token_url", "token_url", "authorization_url", "refresh_token_url", "client_id", "client_secret", "credentials_placement",
        "scope", "redirect_uri", "pkce", "username", "password", "access_token", "token_placement", "token_header_prefix", "token_query_param",
        "issuer", "device_authorization_url", "audience", "resource", "refresh_token", "assertion", "client_auth_method", "private_key",
        "client_assertion_alg", "client_assertion_kid", "client_assertion_audience", "extra_token_params", "extra_authorize_params", "id", "user", "nonce",
        "validate_id_token",
    )

    /** An identity provider that serves a discovery document for any issuer. */
    private val http = object : TokenHttp {
        override suspend fun send(request: TokenHttpRequest): TokenHttpResponse {
            val issuer = request.url.substringBefore("/.well-known/")
            return TokenHttpResponse(200, listOf("Content-Type" to "application/json"), """{"issuer":"$issuer","authorization_endpoint":"$issuer/authorize","token_endpoint":"$issuer/token","jwks_uri":"$issuer/jwks","device_authorization_endpoint":"$issuer/device"}""")
        }
    }

    @Test fun `the OAuth examples of the auth guide are valid configurations`(): Unit = runBlocking {
        val blocks = Regex("```yaml\n(auth:\n.*?)```", RegexOption.DOT_MATCHES_ALL).findAll(docs.readText()).map { it.groupValues[1] }.filter { "type: oauth2" in it && "private_key_jwt" !in it /* needs a real key; covered by AuthSchemesRunTest */ }.toList()
        assertTrue(blocks.size >= 7, "expected the guide's examples, found ${blocks.size}")
        for (b in blocks) {
            val auth = LhYaml.decode(Request.serializer(), "name: r\n$b").auth as AuthSpec.OAuth2
            val unknown = auth.config.keys - known
            assertTrue(unknown.isEmpty(), "unknown keys $unknown in\n$b")
            val r = OAuthConfigMapper.resolve(auth.config, OidcDiscovery(http), "c")
            assertTrue(r.config.tokenEndpoint.isNotEmpty(), b)
            assertEquals(OAuthConfigMapper.normalizeGrant(auth.config.getValue("grant_type")), r.grant, b)
        }
        val grants = blocks.map { LhYaml.decode(Request.serializer(), "name: r\n$it").auth as AuthSpec.OAuth2 }.map { it.config["grant_type"] }.toSet()
        assertEquals(setOf("authorization_code", "client_credentials", "device_code", "refresh_token", "jwt_bearer", "password"), grants)
    }
}
