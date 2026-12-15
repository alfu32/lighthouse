package lh.auth

import java.security.KeyPairGenerator
import java.security.Signature
import java.time.Instant
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class NewSchemesTest {
    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    // ---- OAuth 1.0a ---------------------------------------------------------------------------------------

    @Test fun `oauth1 HMAC-SHA1 matches the OAuth Core 1_0 appendix A vector`() {
        val r = AuthRequest("GET", "http://photos.example.net/photos?file=vacation.jpg&size=original")
        val p = OAuth1.Params("dpf43f3p2l4k3l03", "kd94hf93k423kf44", "nnch734d00sl2jdk", "pfkkdhi9sl3r4s00", timestamp = "1191242096", nonce = "kllo9940pd9333jh")
        OAuth1.apply(r, p)
        val h = assertNotNull(r.header("Authorization"))
        assertTrue(h.startsWith("OAuth "), h)
        assertTrue(h.contains("oauth_signature=\"tR3%2BTy81lMeYAr%2FFid0kMTYa%2FWM%3D\""), h)
    }

    @Test fun `oauth1 base string matches RFC 5849 section 3_4_1`() {
        val r = AuthRequest("POST", "http://example.com/request?b5=%3D%253D&a3=a&c%40=&a2=r%20b",
            mutableListOf("Content-Type" to "application/x-www-form-urlencoded"), "c2&a3=2+q".toByteArray())
        val oauth = listOf("oauth_consumer_key" to "9djdj82h48djs9d2", "oauth_token" to "kkk9d7dh3k39sjv7", "oauth_signature_method" to "HMAC-SHA1",
            "oauth_timestamp" to "137131201", "oauth_nonce" to "7d8f3e4a")
        assertEquals(
            "POST&http%3A%2F%2Fexample.com%2Frequest&a2%3Dr%2520b%26a3%3D2%2520q%26a3%3Da%26b5%3D%253D%25253D%26c%2540%3D%26c2%3D%26oauth_consumer_key%3D9djdj82h48djs9d2%26oauth_nonce%3D7d8f3e4a%26oauth_signature_method%3DHMAC-SHA1%26oauth_timestamp%3D137131201%26oauth_token%3Dkkk9d7dh3k39sjv7",
            OAuth1.baseString(r, oauth),
        )
    }

    @Test fun `oauth1 base uri normalizes case and default ports`() {
        assertEquals("http://example.com/r%20v/X", OAuth1.baseUri(AuthRequest("GET", "HTTP://EXAMPLE.COM:80/r%20v/X?id=123")))
        assertEquals("https://www.example.net:8080/", OAuth1.baseUri(AuthRequest("GET", "https://www.example.net:8080/?q=1")))
    }

    @Test fun `oauth1 PLAINTEXT, HMAC-SHA256 and RSA-SHA1`() {
        val plain = AuthRequest("GET", "https://x.test/a")
        OAuth1.apply(plain, OAuth1.Params("ck", "cs&1", "t", "ts", signatureMethod = "PLAINTEXT", timestamp = "1", nonce = "n"))
        assertTrue(plain.header("Authorization")!!.contains("oauth_signature=\"cs%25261%26ts\""), plain.header("Authorization"))

        val h256 = AuthRequest("GET", "https://x.test/a")
        OAuth1.apply(h256, OAuth1.Params("ck", "cs", signatureMethod = "HMAC-SHA256", timestamp = "1", nonce = "n"))
        val base = OAuth1.baseString(AuthRequest("GET", "https://x.test/a"), listOf("oauth_consumer_key" to "ck", "oauth_signature_method" to "HMAC-SHA256", "oauth_timestamp" to "1", "oauth_nonce" to "n", "oauth_version" to "1.0"))
        val expected = Base64.getEncoder().encodeToString(Codec.hmac("HmacSHA256", "cs&".toByteArray(), base.toByteArray()))
        assertTrue(h256.header("Authorization")!!.contains("oauth_signature=\"${OAuth1.enc(expected)}\""))

        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val pem = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(kp.private.encoded) + "\n-----END PRIVATE KEY-----"
        val rsa = AuthRequest("GET", "https://x.test/a?z=1")
        val params = OAuth1.Params("ck", signatureMethod = "RSA-SHA1", privateKeyPem = pem, timestamp = "5", nonce = "nn", placement = OAuth1.Placement.QUERY)
        OAuth1.apply(rsa, params)
        val sigEnc = rsa.url.substringAfter("oauth_signature=")
        val sig = Base64.getDecoder().decode(java.net.URLDecoder.decode(sigEnc, "UTF-8"))
        val b = OAuth1.baseString(AuthRequest("GET", "https://x.test/a?z=1"), listOf("oauth_consumer_key" to "ck", "oauth_signature_method" to "RSA-SHA1", "oauth_timestamp" to "5", "oauth_nonce" to "nn", "oauth_version" to "1.0"))
        assertTrue(Signature.getInstance("SHA1withRSA").apply { initVerify(kp.public); update(b.toByteArray()) }.verify(sig))
        assertNull(rsa.header("Authorization"))
        assertFailsWith<IllegalArgumentException> { OAuth1.apply(AuthRequest("GET", "https://x.test/"), OAuth1.Params("ck", signatureMethod = "RSA-SHA1")) }
        assertFailsWith<IllegalArgumentException> { OAuth1.apply(AuthRequest("GET", "https://x.test/"), OAuth1.Params("ck", signatureMethod = "NOPE")) }
    }

    @Test fun `oauth1 body placement and body hash`() {
        val r = AuthRequest("POST", "https://x.test/a", mutableListOf("Content-Type" to "application/x-www-form-urlencoded; charset=utf-8"), "a=1".toByteArray())
        OAuth1.apply(r, OAuth1.Params("ck", "cs", placement = OAuth1.Placement.BODY, timestamp = "1", nonce = "n"))
        val body = String(r.body!!)
        assertTrue(body.startsWith("a=1&oauth_consumer_key=ck&"), body); assertTrue(body.contains("oauth_signature="))
        assertFailsWith<IllegalArgumentException> { OAuth1.apply(AuthRequest("POST", "https://x.test/a", body = "{}".toByteArray()), OAuth1.Params("ck", placement = OAuth1.Placement.BODY)) }
        val j = AuthRequest("POST", "https://x.test/a", mutableListOf("Content-Type" to "application/json"), "Hello World!".toByteArray())
        OAuth1.apply(j, OAuth1.Params("ck", "cs", includeBodyHash = true, timestamp = "1", nonce = "n"))
        // SHA-1("Hello World!") from the OAuth Request Body Hash spec
        assertTrue(j.header("Authorization")!!.contains("oauth_body_hash=\"Lve95gjOVATpfV8EL5X4nxwjKHE%3D\""), j.header("Authorization"))
    }

    // ---- Hawk ---------------------------------------------------------------------------------------------

    @Test fun `hawk README vectors`() {
        val key = "werxhqb98rpaxn39848xrunpaw3489ruxnpa98w4rxn"
        val get = AuthRequest("GET", "http://example.com:8000/resource/1?b=1&a=2")
        Hawk.apply(get, Hawk.Params("dh37fgj492je", key, ext = "some-app-ext-data", nonce = "j4h3g2", timestamp = "1353832234"))
        assertEquals("Hawk id=\"dh37fgj492je\", ts=\"1353832234\", nonce=\"j4h3g2\", ext=\"some-app-ext-data\", mac=\"6R4rV5iE+NPoym+WwjeHzjAGXUtLNIxmo1vpMofpLAE=\"", get.header("Authorization"))

        val post = AuthRequest("POST", "http://example.com:8000/resource/1?b=1&a=2", mutableListOf("Content-Type" to "text/plain"), "Thank you for flying Hawk".toByteArray())
        Hawk.apply(post, Hawk.Params("dh37fgj492je", key, ext = "some-app-ext-data", nonce = "j4h3g2", timestamp = "1353832234", includePayloadHash = true))
        val h = post.header("Authorization")!!
        assertTrue(h.contains("hash=\"Yi9LfIIFRtBEPt74PVmbTF/xVAwPn7ub15ePICfgnuY=\""), h)
        assertTrue(h.contains("mac=\"aSe1DERmZuRl3pI36/9BdZmnErTw3sNzOOAUlfeKjVw=\""), h)
    }

    @Test fun `hawk generates ts and nonce, default ports, and rejects unknown algorithms`() {
        val r = AuthRequest("GET", "https://example.com/x")
        Hawk.apply(r, Hawk.Params("i", "k", app = "app1", dlg = "d"), Instant.ofEpochSecond(1700000000))
        val h = r.header("Authorization")!!
        assertTrue(h.contains("ts=\"1700000000\"") && h.contains("app=\"app1\", dlg=\"d\""), h)
        assertTrue(Regex("nonce=\"[A-Za-z0-9]{6}\"").containsMatchIn(h))
        assertFailsWith<IllegalArgumentException> { Hawk.apply(AuthRequest("GET", "https://e.test/"), Hawk.Params("i", "k", algorithm = "md5")) }
    }

    // ---- NTLM ---------------------------------------------------------------------------------------------

    @Test fun `md4 RFC 1320 vectors`() {
        assertEquals("31d6cfe0d16ae931b73c59d7e0c089c0", Md4.digest(ByteArray(0)).hex())
        assertEquals("a448017aaf21d8525fc10ae87aa6729d", Md4.digest("abc".toByteArray()).hex())
        assertEquals("e33b4ddc9c38f2199c3e7b164fcc0536", Md4.digest("12345678901234567890123456789012345678901234567890123456789012345678901234567890".toByteArray()).hex())
    }

    @Test fun `ntlmv2 MS-NLMP 4_2_4 vectors`() {
        assertEquals("0c868a403bfd7a93a3001ef22ef02e3f", Ntlm.ntowfv2("User", "Password", "Domain").hex())
        val targetInfo = hex("02000c0044006f006d00610069006e0001000c005300650072007600650072000000000")
            .let { hex("02000c0044006f006d00610069006e0001000c00530065007200760065007200" + "00000000") }
        val r = Ntlm.responses("User", "Password", "Domain", hex("0123456789abcdef"), hex("aaaaaaaaaaaaaaaa"), 0, targetInfo)
        assertEquals("86c35097ac9cec102554764a57cccc19aaaaaaaaaaaaaaaa", r.lm.hex())
        assertEquals("68cd0ab851e51c96aabc927bebef6a1c", r.ntProof.hex())
        assertContentEquals(r.ntProof, r.nt.copyOfRange(0, 16))
    }

    @Test fun `ntlm type1 type2 type3 round trip`() {
        val t1 = Base64.getDecoder().decode(Ntlm.type1())
        assertEquals("NTLMSSP\u0000", String(t1.copyOfRange(0, 8), Charsets.US_ASCII)); assertEquals(1, t1[8].toInt())
        // MS-NLMP 4.2.4.3 CHALLENGE_MESSAGE
        val t2 = hex("4e544c4d53535000020000000c000c003800000033828ae20123456789abcdef00000000000000002400240044000000060070170000000f" +
            "53006500720076006500720002000c0044006f006d00610069006e0001000c0053006500720076006500720000000000")
        val c = assertNotNull(Ntlm.parseType2(Base64.getEncoder().encodeToString(t2)))
        assertEquals("0123456789abcdef", c.serverChallenge.hex()); assertEquals("Server", c.targetName)
        assertEquals("02000c0044006f006d00610069006e0001000c0053006500720076006500720000000000", c.targetInfo.hex())
        val t3 = Base64.getDecoder().decode(Ntlm.type3(c, "Domain\\User", "Password", workstation = "COMPUTER", clientChallenge = hex("aaaaaaaaaaaaaaaa"), time = 0))
        assertEquals(3, t3[8].toInt())
        val s = t3.hex()
        assertTrue(s.contains("86c35097ac9cec102554764a57cccc19aaaaaaaaaaaaaaaa"), "LMv2 response")
        assertTrue(s.contains("68cd0ab851e51c96aabc927bebef6a1c0101000000000000"), "NTLMv2 response")
        assertTrue(s.contains("44006f006d00610069006e00" + "5500730065007200" + "43004f004d0050005500540045005200"), "domain, user, workstation")
        assertNull(Ntlm.parseType2("AAAA")); assertNull(Ntlm.parseType2("not base64!"))
        assertEquals("abc=", Ntlm.challengeToken(listOf("Negotiate", "NTLM abc="))); assertEquals("", Ntlm.challengeToken(listOf("Negotiate, NTLM")))
        assertNull(Ntlm.challengeToken(listOf("Basic realm=x")))
    }

    // ---- AWS SigV4 additions ------------------------------------------------------------------------------

    @Test fun `sigv4 get-vanilla and post-vanilla suite vectors`() {
        val creds = AwsCredentials("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY")
        val now = Instant.parse("2015-08-30T12:36:00Z")
        val g = AuthRequest("GET", "https://example.amazonaws.com/")
        AwsSigV4.sign(g, creds, "us-east-1", "service", now)
        assertTrue(g.header("Authorization")!!.endsWith("Signature=5fa00fa31553b73ebf1942676e86291e8372ff2a2260956d9b8aae1d763fbf31"), g.header("Authorization"))
        val p = AuthRequest("POST", "https://example.amazonaws.com/")
        AwsSigV4.sign(p, creds, "us-east-1", "service", now)
        assertTrue(p.header("Authorization")!!.endsWith("Signature=5da7c1a2acd57cee7505fc6676e4e544621c30862966e37dddb68e92efbe5d6b"), p.header("Authorization"))
    }

    @Test fun `sigv4 S3 presigned URL documentation vector`() {
        val r = AuthRequest("GET", "https://examplebucket.s3.amazonaws.com/test.txt")
        AwsSigV4.presign(r, AwsCredentials("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY"), "us-east-1", "s3", Instant.parse("2013-05-24T00:00:00Z"), 86400)
        assertEquals(
            "https://examplebucket.s3.amazonaws.com/test.txt?X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=AKIAIOSFODNN7EXAMPLE%2F20130524%2Fus-east-1%2Fs3%2Faws4_request" +
                "&X-Amz-Date=20130524T000000Z&X-Amz-Expires=86400&X-Amz-SignedHeaders=host&X-Amz-Signature=aeeed9bbccd4d02ee5c0109b86d86835f995330da4c265957d157751f604d404",
            r.url,
        )
        assertNull(r.header("Authorization"))
    }

    @Test fun `sigv4 S3 header vector with payload hash, session token and unsigned payload`() {
        // S3 docs "GET Object" example
        val creds = AwsCredentials("AKIAIOSFODNN7EXAMPLE", "wJalrXUtnFEMI/K7MDENG/bPxRfiCYEXAMPLEKEY")
        val r = AuthRequest("GET", "https://examplebucket.s3.amazonaws.com/test.txt", mutableListOf("Range" to "bytes=0-9"))
        AwsSigV4.sign(r, creds, "us-east-1", "s3", Instant.parse("2013-05-24T00:00:00Z"))
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855", r.header("x-amz-content-sha256"))
        // the documented signature also signs `range`; we sign host + x-amz-* only, so check structure, not that value
        assertTrue(r.header("Authorization")!!.contains("SignedHeaders=host;x-amz-content-sha256;x-amz-date"), r.header("Authorization"))

        val u = AuthRequest("PUT", "https://b.s3.amazonaws.com/k", body = "data".toByteArray())
        AwsSigV4.sign(u, creds.copy(sessionToken = "TOKEN"), "eu-west-1", "s3", Instant.parse("2013-05-24T00:00:00Z"), unsignedPayload = true)
        assertEquals("UNSIGNED-PAYLOAD", u.header("X-Amz-Content-Sha256")); assertEquals("TOKEN", u.header("X-Amz-Security-Token"))
        assertTrue(u.header("Authorization")!!.contains("x-amz-security-token"))
        val q = AuthRequest("GET", "https://svc.eu-west-1.amazonaws.com/p?b=2&a=1#frag")
        AwsSigV4.presign(q, creds.copy(sessionToken = "TOK/EN"), "eu-west-1", "execute-api", Instant.parse("2013-05-24T00:00:00Z"))
        assertTrue(q.url.endsWith("&X-Amz-Security-Token=TOK%2FEN#frag"), q.url); assertTrue(q.url.contains("X-Amz-Expires=900"))
    }
}
