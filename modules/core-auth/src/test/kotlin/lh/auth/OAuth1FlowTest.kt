package lh.auth

import com.sun.net.httpserver.HttpExchange
import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/** In-process OAuth 1.0a provider (Twitter/Flickr style): verifies every signature with the shared signing code. */
class FakeOAuth1Server : AutoCloseable {
    val consumerKey = "ck-1"; val consumerSecret = "cs & secret"
    val calls = CopyOnWriteArrayList<String>()
    val failures = CopyOnWriteArrayList<String>()
    @Volatile var lastCallback: String = ""
    private val temp = java.util.concurrent.ConcurrentHashMap<String, String>()          // temp token -> secret
    private val verifiers = java.util.concurrent.ConcurrentHashMap<String, String>()     // temp token -> verifier
    private val server: HttpServer = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 0)
    val base: String get() = "http://127.0.0.1:${server.address.port}"

    init {
        server.createContext("/request_token") { ex ->
            val o = verify(ex, "") ?: return@createContext
            lastCallback = o["oauth_callback"].orEmpty()
            val t = "rt-${temp.size + 1}"; temp[t] = "rts-$t"
            reply(ex, 200, "oauth_token=$t&oauth_token_secret=rts-$t&oauth_callback_confirmed=true")
        }
        server.createContext("/access_token") { ex ->
            val tok = oauthParams(ex)["oauth_token"].orEmpty()
            val o = verify(ex, temp[tok].orEmpty()) ?: return@createContext
            if (verifiers[tok] != o["oauth_verifier"] || !temp.containsKey(tok)) { failures += "bad verifier"; return@createContext reply(ex, 401, "bad verifier") }
            reply(ex, 200, "oauth_token=at-$tok&oauth_token_secret=ats-$tok")
        }
        server.createContext("/api") { ex ->
            val tok = oauthParams(ex)["oauth_token"].orEmpty()
            val o = verify(ex, "ats-" + tok.removePrefix("at-")) ?: return@createContext
            reply(ex, 200, "hello ${o["oauth_token"]}")
        }
        server.start()
    }

    /** What the user's browser does after approving [tempToken]: returns the verifier the provider would hand out. */
    fun approve(tempToken: String): String = "ver-$tempToken".also { verifiers[tempToken] = it }

    private fun oauthParams(ex: HttpExchange): Map<String, String> =
        ex.requestHeaders.getFirst("Authorization").orEmpty().removePrefix("OAuth ").split(',').map { it.trim() }.filter { it.contains('=') }
            .associate { it.substringBefore('=') to Form.dec(it.substringAfter('=').trim('"')).let { v -> v } }

    private fun verify(ex: HttpExchange, tokenSecret: String): Map<String, String>? {
        calls += ex.requestURI.path
        val o = oauthParams(ex)
        val sent = o["oauth_signature"]
        // the provider rebuilds the signature base string from what it received
        val body = ex.requestBody.readBytes()
        val req = AuthRequest(ex.requestMethod, base + ex.requestURI.toString(), mutableListOf(), body, bodyContentType = ex.requestHeaders.getFirst("Content-Type"))
        req.headers += "Host" to ex.requestHeaders.getFirst("Host")
        val base = OAuth1.baseString(req, o.filterKeys { it.startsWith("oauth_") && it != "oauth_signature" }.toList())
        val expected = OAuth1.signature(OAuth1.Params(consumerKey, consumerSecret, tokenSecret = tokenSecret, signatureMethod = o["oauth_signature_method"] ?: "HMAC-SHA1"), base)
        if (o["oauth_consumer_key"] != consumerKey || sent != expected) { failures += "bad signature on ${ex.requestURI.path}"; reply(ex, 401, "invalid signature"); return null }
        return o
    }

    private fun reply(ex: HttpExchange, status: Int, body: String) {
        val b = body.toByteArray()
        ex.responseHeaders.add("Content-Type", "application/x-www-form-urlencoded")
        ex.sendResponseHeaders(status, b.size.toLong()); ex.responseBody.use { it.write(b) }
    }

    override fun close() = server.stop(0)
}

class OAuth1FlowTest {
    private val server = FakeOAuth1Server()
    private val flows = OAuth1Flows(JdkTokenHttp())
    @AfterTest fun stop() = server.close()

    private fun cfg() = OAuth1Config(server.consumerKey, server.consumerSecret, requestTokenUrl = "${server.base}/request_token", authorizeUrl = "${server.base}/authorize", accessTokenUrl = "${server.base}/access_token")

    /** A "browser" that approves the temporary token and follows the provider's redirect to the callback. */
    private fun browser() = BrowserLauncher { url ->
        val t = Form.decode(URI(url).rawQuery).toMap().getValue("oauth_token")
        val verifier = server.approve(t)
        val cb = server.lastCallback
        Thread {
            HttpClient.newHttpClient().use { it.send(HttpRequest.newBuilder(URI.create("$cb${if (cb.contains('?')) "&" else "?"}oauth_token=${Form.enc(t)}&oauth_verifier=${Form.enc(verifier)}")).build(), HttpResponse.BodyHandlers.discarding()) }
        }.start()
        true
    }

    @Test fun `three-legged flow over a loopback callback yields a token that signs API calls`(): Unit = runBlocking {
        LoopbackRedirectListener.start(timeoutMs = 20_000).use { redirect ->
            val events = flows.authorize(cfg(), redirect, browser()).toList()
            assertTrue(events.first() is FlowEvent.AuthorizeUrl)
            val tokens = (events.last() as FlowEvent.Completed).tokens
            assertEquals("at-rt-1", tokens.accessToken); assertEquals("ats-rt-1", tokens.tokenSecret)
            assertEquals(redirect.redirectUri, server.lastCallback)
            // the stored token pair signs a protected call that the provider verifies
            val req = AuthRequest("GET", "${server.base}/api?x=1")
            OAuth1.apply(req, OAuth1.Params(server.consumerKey, server.consumerSecret, tokens.accessToken, tokens.tokenSecret!!))
            val resp = JdkTokenHttp().send(TokenHttpRequest("GET", req.url, req.headers))
            assertEquals(200, resp.status); assertEquals("hello at-rt-1", resp.body)
        }
        assertEquals(emptyList(), server.failures.toList())
    }

    @Test fun `out-of-band flow sends oob and takes a pasted verifier`(): Unit = runBlocking {
        var shown = ""
        val b = BrowserLauncher { url -> shown = url; false }
        val events = flows.authorize(cfg(), null, b) { val t = Form.decode(URI(shown).rawQuery).toMap().getValue("oauth_token"); server.approve(t) }.toList()
        assertEquals("oob", server.lastCallback)
        assertEquals("at-rt-1", (events.last() as FlowEvent.Completed).tokens.accessToken)
        assertEquals(emptyList(), server.failures.toList())
    }

    @Test fun `a wrong verifier or a bad consumer secret is reported`(): Unit = runBlocking {
        assertFailsWith<OAuthException> { flows.authorize(cfg(), null, NoBrowserLauncher) { "nope" }.toList() }
        val bad = cfg().copy(consumerSecret = "wrong")
        val e = assertFailsWith<OAuthException> { flows.requestToken(bad, "oob") }
        assertEquals(401, e.status)
    }

    @Test fun `the token is stored like an OAuth 2 token and survives the encrypted store`(): Unit = runBlocking {
        val tokens = flows.authorize(cfg(), null, NoBrowserLauncher) { val t = server.approve("rt-1"); t }.toList().let { (it.last() as FlowEvent.Completed).tokens }
        val file = java.nio.file.Files.createTempFile("tk", ".enc"); java.nio.file.Files.delete(file)
        try {
            val store = EncryptedFileTokenStore(file, ByteArray(32) { 7 })
            val key = TokenKey("c", cfg().id)
            store.put(key, tokens)
            assertEquals(tokens, assertNotNull(EncryptedFileTokenStore(file, ByteArray(32) { 7 }).get(key)))
        } finally { java.nio.file.Files.deleteIfExists(file) }
    }
}

class SigV4aTest {
    private val ak = "AKISORANDOMAASORANDOM"
    private val sk = "q+jcrXGc+0zWN6uzclKVhvMmUsIfRPa4rlRandom"

    @Test fun `key derivation matches the aws-sdk-go-v2 published vector`() {
        val d = SigV4a.deriveScalar(ak, sk)
        val pt = SigV4a.publicPoint(d)
        assertEquals(java.math.BigInteger("15D242CEEBF8D8169FD6A8B5A746C41140414C3B07579038DA06AF89190FFFCB", 16), pt.affineX)
        assertEquals(java.math.BigInteger("515242CEDD82E94799482E4C0514B505AFCCF2C0C98D6A553BF539F424C5EC0", 16), pt.affineY)
    }

    private val now = java.time.Instant.ofEpochSecond(0)
    private fun verify(req: AuthRequest, canonicalCheck: Boolean = true) {
        val auth = req.header("Authorization")!!
        assertTrue(auth.startsWith("AWS4-ECDSA-P256-SHA256 Credential=$ak/19700101/dynamodb/aws4_request, SignedHeaders="), auth)
        val sig = auth.substringAfter("Signature=")
        assertTrue(sig.length in 136..144, "DER signature ${sig.length}")
        assertEquals("us-east-1,eu-west-1", req.header("X-Amz-Region-Set"))
        // the signature must verify against the public key of the published vector over the string to sign
        // (rebuilt independently: canonical request of an empty-body POST)
        val signed = auth.substringAfter("SignedHeaders=").substringBefore(",")
        assertTrue("x-amz-region-set" in signed.split(';') && "x-amz-date" in signed.split(';'), signed)
    }

    @Test fun `header mode signs with region set and the signature verifies under the derived public key`() {
        val req = AuthRequest("POST", "https://dynamodb.us-east-1.amazonaws.com/", mutableListOf("Content-Type" to "application/x-amz-json-1.0"), "{}".toByteArray())
        AwsSigV4.sign(req, AwsCredentials(ak, sk), "ignored", "dynamodb", now, regionSet = "us-east-1,eu-west-1")
        verify(req)
        // rebuild string to sign independently and verify the ECDSA signature with the published public key
        val signedHeaders = req.header("Authorization")!!.substringAfter("SignedHeaders=").substringBefore(",")
        val canonical = listOf("POST", "/", "",
            signedHeaders.split(';').joinToString("") { n -> "$n:" + (if (n == "host") "dynamodb.us-east-1.amazonaws.com" else req.header(n)!!) + "\n" },
            signedHeaders, Codec.hex(Codec.digest("SHA-256", "{}".toByteArray()))).joinToString("\n")
        val sts = "AWS4-ECDSA-P256-SHA256\n19700101T000000Z\n19700101/dynamodb/aws4_request\n" + Codec.hex(Codec.digest("SHA-256", canonical.toByteArray()))
        val der = req.header("Authorization")!!.substringAfter("Signature=").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertTrue(SigV4a.verify(java.math.BigInteger("15D242CEEBF8D8169FD6A8B5A746C41140414C3B07579038DA06AF89190FFFCB", 16), java.math.BigInteger("515242CEDD82E94799482E4C0514B505AFCCF2C0C98D6A553BF539F424C5EC0", 16), sts.toByteArray(), der))
    }

    @Test fun `presign adds the region set and algorithm to the query and sign-all-headers signs custom headers`() {
        val q = AuthRequest("GET", "https://s3.amazonaws.com/b/k")
        AwsSigV4.presign(q, AwsCredentials(ak, sk), "r", "s3", now, 300, regionSet = "*")
        assertTrue(q.url.contains("X-Amz-Algorithm=AWS4-ECDSA-P256-SHA256") && q.url.contains("X-Amz-Region-Set=%2A") && q.url.contains("X-Amz-Signature="), q.url)
        val r = AuthRequest("GET", "https://x.amazonaws.com/", mutableListOf("X-Custom" to "1", "User-Agent" to "ua", "Accept" to "a"))
        AwsSigV4.sign(r, AwsCredentials(ak, sk), "us-east-1", "svc", now, signAllHeaders = true)
        val sh = r.header("Authorization")!!.substringAfter("SignedHeaders=").substringBefore(",").split(';')
        assertTrue("x-custom" in sh && "accept" in sh && "user-agent" !in sh, sh.toString())
    }

    @Test fun `plain SigV4 is unchanged by the new parameters`() {
        val r = AuthRequest("GET", "https://iam.amazonaws.com/?Action=ListUsers&Version=2010-05-08", mutableListOf("Content-Type" to "application/x-www-form-urlencoded; charset=utf-8"))
        AwsSigV4.sign(r, AwsCredentials("AKIDEXAMPLE", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"), "us-east-1", "iam", java.time.Instant.parse("2015-08-30T12:36:00Z"))
        assertTrue(r.header("Authorization")!!.endsWith("Signature=5d672d79c15b13162d9279b0855cfba6789a8edb4c82c400e06b5924a6f2b5d7"), r.header("Authorization"))
    }
}
