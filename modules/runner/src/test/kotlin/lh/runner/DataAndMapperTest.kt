package lh.runner

import kotlinx.coroutines.runBlocking
import lh.auth.ClientAuthMethod
import lh.auth.PkceMethod
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class DataAndMapperTest {
    @Test fun csvHandlesQuotesBomAndBlankLines() {
        val rows = DataFiles.parseCsv("a,b\r\n\"x,1\",\"he said \"\"hi\"\"\"\r\n\r\ny\r\n", ',')
        assertEquals(listOf(mapOf("a" to "x,1", "b" to "he said \"hi\""), mapOf("a" to "y", "b" to "")), rows)
    }

    @Test fun jsonDataFlattensPrimitivesAndKeepsNestedAsJson() {
        val rows = DataFiles.parseJson("""[{"a":1,"b":"x","c":null,"d":{"k":[1]}}]""")
        assertEquals(mapOf("a" to "1", "b" to "x", "c" to "", "d" to """{"k":[1]}"""), rows.single())
        assertFailsWith<DataFileException> { DataFiles.parseJson("""{"not":"array"}""") }
    }

    /** The importers' normalized vocabulary (lh.importers.OAuthKeys) must map unchanged. */
    @Test fun importerKeyVocabularyMapsToOAuthConfig() = runBlocking {
        val r = OAuthConfigMapper.resolve(mapOf(
            "grant_type" to "authorization_code", "authorization_url" to "https://idp/authorize", "access_token_url" to "https://idp/token",
            "client_id" to "c", "client_secret" to "s", "scope" to "openid profile", "pkce" to "true", "redirect_uri" to "http://127.0.0.1:8080/cb",
            "credentials_placement" to "body", "token_placement" to "query", "token_header_prefix" to "Token",
        ), null, "col")
        assertEquals("authorization_code", r.grant); assertEquals(PkceMethod.S256, r.pkce)
        assertEquals(ClientAuthMethod.CLIENT_SECRET_POST, r.config.client.method)
        assertEquals(listOf("openid", "profile"), r.config.scopes)
        assertEquals("https://idp/authorize", r.config.authorizationEndpoint)
        assertEquals("query", r.placement); assertEquals("Token", r.headerPrefix); assertEquals("http://127.0.0.1:8080/cb", r.redirectUri)
    }

    @Test fun grantAliasesAndDeprecatedImplicit() = runBlocking {
        fun g(v: String) = OAuthConfigMapper.normalizeGrant(v)
        assertEquals("password", g("password_credentials")); assertEquals("authorization_code", g("authorization_code_with_pkce"))
        assertEquals("device_code", g("urn:ietf:params:oauth:grant-type:device_code"))
        assertFailsWith<lh.auth.OAuthException> { g("implicit") }
    }

    @Test fun staticAccessTokenWithoutGrant() {
        assertEquals("t", OAuthConfigMapper.staticToken(mapOf("access_token" to "t")))
        assertEquals(null, OAuthConfigMapper.staticToken(mapOf("access_token" to "t", "grant_type" to "client_credentials")))
    }
}
