package lh.app

import kotlinx.coroutines.runBlocking
import lh.http.HttpEngine
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What the panel says about the tokens of a login, against the in-process mock IdP (no display needed). */
class OAuthTokenChecksTest {
    private fun config(issuer: String?, registered: String) = buildMap {
        put("grant_type", "authorization_code"); put("client_id", OAuthFixtures.CLIENT); put("scope", "openid profile email")
        put("redirect_uri", registered)
        if (issuer != null) put("issuer", issuer) else { /* endpoints are added by the caller */ }
    }

    @Test fun `a good login is verified against the JWKS and a damaged signature is spelled out`(): Unit = runBlocking {
        val port = OAuthFixtures.freePort(); val registered = "http://127.0.0.1:$port/callback"
        OAuthFixtures.idp(registered).use { idp ->
            val c = newController(tempDir(), HttpEngine(), DrivingBrowser())
            try {
                val raw = config(idp.issuer, registered)
                val t = c.oauth.acquire("col", raw)
                val ok = c.oauth.checkTokens("col", raw, t)
                assertEquals(true, ok.getValue("ID token").ok, ok.toString())
                assertTrue("Signature verified against the provider's JWKS (RS256, key id " in ok.getValue("ID token").text, ok.getValue("ID token").text)
                assertEquals(true, ok.getValue("Access token").ok)

                // the last character of the signature changed: still a JWT, no longer the provider's
                val id = t.idToken!!
                val bad = id.dropLast(2) + (if (id.takeLast(2) == "AA") "BB" else "AA")
                val broken = c.oauth.checkTokens("col", raw, t.copy(idToken = bad))
                assertEquals(false, broken.getValue("ID token").ok)
                assertTrue("NOT verified" in broken.getValue("ID token").text && "signature" in broken.getValue("ID token").text, broken.getValue("ID token").text)

                // the client ID is not the audience: the failure is named
                val wrongAud = c.oauth.checkTokens("col", raw + ("client_id" to "someone-else"), t)
                assertEquals(false, wrongAud.getValue("ID token").ok)
                assertTrue("FAILED: aud does not contain client_id" in wrongAud.getValue("ID token").text, wrongAud.getValue("ID token").text)

                // no issuer: nothing can be fetched, and the panel says why instead of showing a green check
                val noIssuer = c.oauth.checkTokens("col", raw - "issuer", t)
                assertEquals(null, noIssuer.getValue("ID token").ok)
                assertTrue("set the Issuer" in noIssuer.getValue("ID token").text)
                assertFalse(noIssuer.values.any { it.ok == true })

                // opaque tokens are not JWTs: there is nothing to check
                assertTrue(c.oauth.checkTokens("col", raw, t.copy(accessToken = "opaque-token", idToken = null)).isEmpty())
            } finally { c.close() }
        }
    }
}
