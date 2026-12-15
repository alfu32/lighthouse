package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.crypto.MACVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jwt.SignedJWT
import java.time.Instant
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SimpleAuthTest {
    @Test fun `basic auth RFC 7617 vector`() {
        val r = AuthRequest("GET", "https://x.test/")
        BasicAuth.apply(r, "Aladdin", "open sesame")
        assertEquals("Basic QWxhZGRpbjpvcGVuIHNlc2FtZQ==", r.header("authorization"))
        BasicAuth.apply(r, "a", "b") // replaces, never duplicates
        assertEquals(1, r.headers.count { it.first.equals("Authorization", true) })
    }

    @Test fun `basic auth encodes non-ascii as UTF-8`() {
        assertEquals("Basic " + java.util.Base64.getEncoder().encodeToString("test:123£".toByteArray()), BasicAuth.headerValue("test", "123£"))
    }

    @Test fun `bearer and custom prefix`() {
        val r = AuthRequest("GET", "https://x.test/")
        BearerAuth.apply(r, "tok"); assertEquals("Bearer tok", r.header("Authorization"))
        BearerAuth.apply(r, "tok", "Token"); assertEquals("Token tok", r.header("Authorization"))
    }

    @Test fun `api key in header query and cookie`() {
        val h = AuthRequest("GET", "https://x.test/p"); ApiKeyAuth.apply(h, "X-Api-Key", "k1"); assertEquals("k1", h.header("x-api-key"))
        val q = AuthRequest("GET", "https://x.test/p?a=1#frag"); ApiKeyAuth.apply(q, "key", "a b&c", ApiKeyLocation.QUERY)
        assertEquals("https://x.test/p?a=1&key=a+b%26c#frag", q.url)
        val c = AuthRequest("GET", "https://x.test/", mutableListOf("Cookie" to "s=1")); ApiKeyAuth.apply(c, "k", "v", ApiKeyLocation.COOKIE)
        assertEquals("s=1; k=v", c.header("Cookie"))
    }

    @Test fun `digest RFC 2617 vector`() {
        val challenge = """Digest realm="testrealm@host.com", qop="auth,auth-int", nonce="dcd98b7102dd2f0e8b11d0f600bfb0c093", opaque="5ccc069c403ebaf9f0171e9517f40e41""""
        val c = assertNotNull(DigestAuth.parseChallenge(challenge))
        assertEquals(listOf("auth", "auth-int"), c.qop)
        val header = DigestAuth.authorization(c, "GET", "/dir/index.html", "Mufasa", "Circle Of Life", 1, "0a4f113b")
        assertTrue(header.contains("""response="6629fae49393a05397450978507c4ef1""""), header)
        assertTrue(header.contains("qop=auth, nc=00000001, cnonce=\"0a4f113b\""))
        assertTrue(header.contains("""opaque="5ccc069c403ebaf9f0171e9517f40e41""""))
    }

    @Test fun `digest RFC 7616 MD5 and SHA-256 vectors`() {
        fun ch(alg: String) = DigestChallenge("http-auth@example.org", "7ypf/xlj9XXwfDPEoM4URrv/xwf94BcCAzFZH4GiTo0v", "FQhe/qaU925kfnzjCev0ciny7QMkPqMAFRtzCUYo5tdS", listOf("auth", "auth-int"), alg)
        val cn = "f2/wE4q74E6zIJEtWaHKaf5wv/H5QzzpXusqGemxURZJ"
        assertTrue(DigestAuth.authorization(ch("MD5"), "GET", "/dir/index.html", "Mufasa", "Circle of Life", 1, cn).contains("8ca523f5e9506fed4657c9700eebdbec"))
        assertTrue(DigestAuth.authorization(ch("SHA-256"), "GET", "/dir/index.html", "Mufasa", "Circle of Life", 1, cn).contains("753927fa0e85d155564e2e272a28d1802ca10daf4496794697cf8db5856cb6c1"))
    }

    @Test fun `digest apply derives uri with query and rejects non digest challenges`() {
        val r = AuthRequest("GET", "https://x.test/dir/index.html?a=1")
        assertTrue(DigestAuth.apply(r, """Digest realm="r", nonce="n", qop="auth"""", "u", "p", cnonce = "cc"))
        assertTrue(r.header("Authorization")!!.contains("""uri="/dir/index.html?a=1""""))
        assertTrue(!DigestAuth.apply(AuthRequest("GET", "https://x.test/"), "Basic realm=x", "u", "p"))
        assertNull(DigestAuth.parseChallenge("Digest realm=\"only-realm\""))
    }

    @Test fun `aws sigv4 get-vanilla vector`() {
        val r = AuthRequest("GET", "https://example.amazonaws.com/")
        AwsSigV4.sign(r, AwsCredentials("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"), "us-east-1", "service", Instant.parse("2015-08-30T12:36:00Z"))
        assertEquals("20150830T123600Z", r.header("X-Amz-Date"))
        assertEquals(
            "AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/20150830/us-east-1/service/aws4_request, SignedHeaders=host;x-amz-date, Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31",
            r.header("Authorization"),
        )
    }

    @Test fun `sigv4 signs session token content type and sorts query`() {
        val r = AuthRequest("POST", "https://svc.us-west-2.amazonaws.com:8443/a b/../c?b=2&a=1&a=0", mutableListOf("Content-Type" to "application/json"), "{}".toByteArray())
        AwsSigV4.sign(r, AwsCredentials("AK", "SK", "TOKEN"), "us-west-2", "svc", Instant.parse("2020-01-01T00:00:00Z"), includeContentSha256 = true)
        val auth = r.header("Authorization")!!
        assertTrue("SignedHeaders=content-type;host;x-amz-content-sha256;x-amz-date;x-amz-security-token," in auth, auth)
        assertEquals("TOKEN", r.header("X-Amz-Security-Token"))
        assertEquals(Codec.hex(Codec.digest("SHA-256", "{}".toByteArray())), r.header("X-Amz-Content-Sha256"))
        // deterministic: signing twice with the same inputs yields the same signature
        val r2 = AuthRequest("POST", "https://svc.us-west-2.amazonaws.com:8443/a b/../c?a=0&a=1&b=2", mutableListOf("Content-Type" to "application/json"), "{}".toByteArray())
        AwsSigV4.sign(r2, AwsCredentials("AK", "SK", "TOKEN"), "us-west-2", "svc", Instant.parse("2020-01-01T00:00:00Z"), includeContentSha256 = true)
        assertEquals(auth, r2.header("Authorization"), "query order and dot-segments are canonicalised")
    }

    @Test fun `jwt bearer HS256 and RS256 round trip`() {
        val secret = ByteArray(32) { it.toByte() }
        val claims = buildJsonObject { put("sub", "u1"); put("exp", 4_000_000_000L) }
        val r = AuthRequest("GET", "https://x.test/")
        JwtBearerAuth.apply(r, JWSAlgorithm.HS256, JwtKey.Hmac(secret), claims, "kid-1")
        val jwt = SignedJWT.parse(r.header("Authorization")!!.removePrefix("Bearer "))
        assertTrue(jwt.verify(MACVerifier(secret)))
        assertEquals("kid-1", jwt.header.keyID); assertEquals("u1", jwt.jwtClaimsSet.subject)

        val rsa = TestTokens.rsaKey("r1")
        val rs = SignedJWT.parse(Jwt.sign(JWSAlgorithm.RS256, JwtKey.Rsa(rsa.toRSAPrivateKey()), claims))
        assertTrue(rs.verify(RSASSAVerifier(rsa.toRSAPublicKey())))
        assertTrue(!rs.verify(RSASSAVerifier(TestTokens.rsaKey("other").toRSAPublicKey())))
    }

    @Test fun `standard claims have iss sub aud jti iat exp`() {
        val c = Jwt.standardClaims("me", "me", "https://aud", MutableClock(Instant.ofEpochSecond(1000)))
        assertEquals(JsonPrimitive(1000L), c["iat"]); assertEquals(JsonPrimitive(1300L), c["exp"])
        assertTrue(c["jti"]!!.toString().length > 10)
    }

    @Test fun `pkce RFC 7636 vector and generated verifier shape`() {
        assertEquals("E9Melhoa2OwvFrEMTJguCHaoeK1t8URWbuGJSstw-cM", Pkce.challenge("dBjftJeZ4CVP-mB92K27uhbUJU1p1r_wW1gFWFOEjXk", PkceMethod.S256))
        val p = Pkce.generate()
        assertEquals(43, p.verifier.length)
        assertTrue(Regex("[A-Za-z0-9\\-._~]{43,128}").matches(p.verifier))
        assertEquals(Pkce.challenge(p.verifier, PkceMethod.S256), p.challenge)
        Pkce.generate(PkceMethod.PLAIN).let { assertEquals(it.verifier, it.challenge) }
        assertTrue(Pkce.generate().verifier != Pkce.generate().verifier)
    }
}
