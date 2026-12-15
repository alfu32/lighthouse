package lh.auth

import com.nimbusds.jose.JWSAlgorithm
import com.nimbusds.jose.JWSObject
import com.nimbusds.jose.crypto.ECDSAVerifier
import com.nimbusds.jose.crypto.RSASSAVerifier
import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class EdgeGridAsapTest {
    // Test cases of akamai/AkamaiOPEN-edgegrid-python (testdata.json / testcases.json).
    private val host = "akaa-baseurl-xxxxxxxxxxx-xxxxxxxxxxxxx.luna.akamaiapis.net"
    private val p = EdgeGrid.Params(
        "akab-client-token-xxx-xxxxxxxxxxxxxxxx", "xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx=", "akab-access-token-xxx-xxxxxxxxxxxxxxxx",
        listOf("X-Test1", "X-Test2", "X-Test3"), 2048, "20140321T19:34:21+0000", "nonce-xx-xxxx-xxxx-xxxx-xxxxxxxxxxxx",
    )
    private fun sig(r: AuthRequest, params: EdgeGrid.Params = p): String { EdgeGrid.apply(r, params); return r.header("Authorization")!!.substringAfter("signature=") }

    @Test fun `simple GET`() = assertEquals("tL+y4hxyHxgWVD30X3pWnGKHcPzmrIF+LThiAOhMxYU=", sig(AuthRequest("GET", "https://$host/")))
    @Test fun `GET with querystring`() = assertEquals("hKDH1UlnQySSHjvIcZpDMbQHihTQ0XyVAKZaApabdeA=", sig(AuthRequest("GET", "https://$host/testapi/v1/t1?p1=1&p2=2")))
    @Test fun `POST inside limit hashes the body`() = assertEquals("hXm4iCxtpN22m4cbZb4lVLW5rhX8Ca82vCFqXzSTPe4=", sig(AuthRequest("POST", "https://$host/testapi/v1/t3", body = "datadatadatadatadatadatadatadata".toByteArray())))
    @Test fun `POST empty body`() = assertEquals("1gEDxeQGD5GovIkJJGcBaKnZ+VaPtrc4qBUHixjsPCQ=", sig(AuthRequest("POST", "https://$host/testapi/v1/t6")))
    @Test fun `POST over max body hashes the first max bytes only`() {
        val big = ByteArray(2049) { 'd'.code.toByte() }
        assertEquals("6Q6PiTipLae6n4GsSIDTCJ54bEbHUBp+4MUXrbQCBoY=", sig(AuthRequest("POST", "https://$host/testapi/v1/t3", body = big)))
    }
    @Test fun `signed header`() = assertEquals("8F9AybcRw+PLxnvT+H0JRkjROrrUgsxJTnRXMzqvcwY=", sig(AuthRequest("GET", "https://$host/testapi/v1/t4", mutableListOf("X-Test1" to "test-simple-header"))))
    @Test fun `header with spaces collapses whitespace`() =
        assertEquals("ucq2AbjCNtobHfCTuS38fdkl5UDdWHZhQX46fYR8CqI=", sig(AuthRequest("GET", "https://$host/testapi/v1/t4", mutableListOf("X-Test1" to "\"     test-header-with-spaces     \""))))

    @Test fun `header form carries the token fields and generated timestamp`() {
        val r = AuthRequest("GET", "https://$host/x")
        EdgeGrid.apply(r, p.copy(timestamp = "", nonce = ""), Instant.parse("2020-01-02T03:04:05Z"))
        val h = r.header("Authorization")!!
        assertTrue(h.startsWith("EG1-HMAC-SHA256 client_token=akab-client-token-xxx-xxxxxxxxxxxxxxxx;access_token=akab-access-token-xxx-xxxxxxxxxxxxxxxx;timestamp=20200102T03:04:05+0000;nonce="), h)
    }

    @Test fun `ASAP signs RS256 with kid and standard claims`() {
        val rsa = TestTokens.rsaKey("k")
        val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(rsa.toPrivateKey().encoded) + "\n-----END PRIVATE KEY-----"
        val r = AuthRequest("GET", "https://api.test/")
        Asap.apply(r, "iss/app", "svc", "iss/key-1", pem, "RS256", now = Instant.ofEpochSecond(1000))
        val jws = JWSObject.parse(r.header("Authorization")!!.removePrefix("Bearer "))
        assertEquals("iss/key-1", jws.header.keyID); assertEquals(JWSAlgorithm.RS256, jws.header.algorithm); assertEquals("JWT", jws.header.type.type)
        assertTrue(jws.verify(RSASSAVerifier(rsa.toRSAPublicKey())))
        val c = kotlinx.serialization.json.Json.parseToJsonElement(jws.payload.toString()).let { it as kotlinx.serialization.json.JsonObject }
        assertEquals("\"iss/app\"", c["iss"].toString()); assertEquals("\"iss/app\"", c["sub"].toString()); assertEquals("\"svc\"", c["aud"].toString())
        assertEquals("1000", c["iat"].toString()); assertEquals("4600", c["exp"].toString()); assertTrue("jti" in c)
    }

    @Test fun `ASAP ES256 and PS256`() {
        val ec = ECKeyGenerator(Curve.P_256).keyID("e").generate()
        val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(ec.toECPrivateKey().encoded) + "\n-----END PRIVATE KEY-----"
        val r = AuthRequest("GET", "https://api.test/")
        Asap.apply(r, "i", "a", "i/k", pem, "ES256")
        assertTrue(JWSObject.parse(r.header("Authorization")!!.removePrefix("Bearer ")).verify(ECDSAVerifier(ec.toECPublicKey())))
        val rsa = TestTokens.rsaKey("k")
        val rp = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder().encodeToString(rsa.toPrivateKey().encoded) + "\n-----END PRIVATE KEY-----"
        val r2 = AuthRequest("GET", "https://api.test/")
        Asap.apply(r2, "i", "a", "i/k", rp, "PS256")
        val j = JWSObject.parse(r2.header("Authorization")!!.removePrefix("Bearer "))
        assertEquals(JWSAlgorithm.PS256, j.header.algorithm); assertTrue(j.verify(RSASSAVerifier(rsa.toRSAPublicKey())))
        assertFailsWith<IllegalArgumentException> { Asap.apply(AuthRequest("GET", "https://x/"), "i", "a", "i/k", rp, "ES256") } // algorithm does not match the key
        assertFailsWith<IllegalArgumentException> { Asap.apply(AuthRequest("GET", "https://x/"), "i", "a", "i/k", rp, "HS256") }
    }
}
