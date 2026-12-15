package lh.runner

import com.nimbusds.jose.jwk.Curve
import com.nimbusds.jose.jwk.gen.ECKeyGenerator
import com.nimbusds.jose.jwk.gen.RSAKeyGenerator
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import lh.auth.AuthRequest
import lh.auth.DigestAuth
import lh.auth.Hawk
import lh.auth.Ntlm
import lh.exec.ExecEvent
import lh.http.HttpEngineConfig
import lh.idp.ClientAuth
import lh.idp.IdpClient
import lh.idp.IdpConfig
import lh.idp.MockIdp
import lh.model.AuthSpec
import lh.model.Body
import lh.model.HttpSpec
import lh.model.KeyValue
import lh.storage.CollectionConfig
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class AuthSchemesRunTest {
    @TempDir lateinit var tmp: Path

    private fun engines() = Engines.default(HttpEngineConfig(cookieStore = null))

    // ---- Digest -------------------------------------------------------------------------------------------

    /** Digest-protected server: verifies the response hash itself (so a wrong computation fails), counts hits. */
    private class DigestServer(private val algorithm: String, private val qop: String, private val user: String, private val pass: String, private val userhash: Boolean = false) : AutoCloseable {
        private fun hashed() = java.security.MessageDigest.getInstance(if (algorithm.startsWith("SHA-512-256")) "SHA-512/256" else if (algorithm.startsWith("SHA-256")) "SHA-256" else "MD5").digest("$user:r".toByteArray()).joinToString("") { "%02x".format(it) }
        val hits = CopyOnWriteArrayList<String>() // "status nc"
        val bodies = CopyOnWriteArrayList<String>()
        @Volatile var nonce = "nonce-1"
        @Volatile var staleNext = false
        private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val base: String get() = "http://127.0.0.1:${server.address.port}"

        init {
            server.createContext("/") { ex ->
                ex.use {
                    val body = it.requestBody.readAllBytes()
                    val auth = it.requestHeaders.getFirst("Authorization")
                    val params = auth?.takeIf { a -> a.startsWith("Digest ") }?.let { a -> parse(a.removePrefix("Digest ")) }
                    var ok = false
                    if (params != null && params["nonce"] == nonce && params["username"] == (if (userhash) hashed() else user) && (params["userhash"] == "true") == userhash) {
                        val c = lh.auth.DigestChallenge("r", nonce, "op", listOf(qop), algorithm, userhash = userhash)
                        val expected = DigestAuth.authorization(c, it.requestMethod, params.getValue("uri"), user, pass, params.getValue("nc").toInt(16), params.getValue("cnonce"), body)
                        ok = expected.contains("response=\"${params["response"]}\"") && params["uri"] == it.requestURI.toString() && params["opaque"] == "op"
                    }
                    if (ok) {
                        hits += "200 ${params!!["nc"]}"; bodies += String(body)
                        it.sendResponseHeaders(200, 2); it.responseBody.write("ok".toByteArray())
                    } else {
                        hits += "401"
                        val stale = if (staleNext) ", stale=true" else ""
                        staleNext = false
                        it.responseHeaders.add("WWW-Authenticate", "Basic realm=\"b\"")
                        it.responseHeaders.add("WWW-Authenticate", "Digest realm=\"r\", nonce=\"$nonce\", opaque=\"op\", qop=\"$qop\", algorithm=$algorithm$stale${if (userhash) ", userhash=true" else ""}")
                        it.sendResponseHeaders(401, -1)
                    }
                }
            }
            server.start()
        }
        private fun parse(s: String) = Regex("""(\w+)=(?:"([^"]*)"|([^,\s]*))""").findAll(s).associate { m -> m.groupValues[1] to (m.groupValues[2].ifEmpty { m.groupValues[3] }) }
        override fun close() = server.stop(0)
    }

    @Test fun digestAnswersTheChallengeOnceThenAuthenticatesPreemptivelyWithTheCachedNonce() {
        DigestServer("SHA-256", "auth", "Mufasa", "Circle of Life").use { srv ->
            val col = buildCollection(
                tmp.resolve("c"),
                CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.Digest("{{u}}", "{{p}}"), vars = listOf(KeyValue("u", "Mufasa"), KeyValue("p", "Circle of Life"))),
                root = listOf(get("01", "/a?x=1"), get("02", "/b"), get("03", "/c", http = HttpSpec("POST", "/c", body = Body.Text("text/plain", "payload")))),
            )
            val logs = mutableListOf<String>()
            val report = runBlocking { Runner(engines()).run(Planner.plan(col), null) { e -> if (e is RunEvent.Exec && e.event is ExecEvent.Log) logs += (e.event as ExecEvent.Log).text } }
            assertTrue(report.passed, report.items.mapNotNull { it.error }.toString())
            assertEquals(listOf(200, 200, 200), report.items.map { it.status })
            // one 401 for the whole run; the nonce count increases with every use of the nonce; the POST body is sent once
            assertEquals(listOf("401", "200 00000001", "200 00000002", "200 00000003"), srv.hits.toList())
            assertEquals(listOf("", "", "payload"), srv.bodies.toList())
            assertTrue(logs.none { it.contains("Circle of Life") }, logs.toString())
        }
    }

    @Test fun digestSessAlgorithmsAndUserhashWorkEndToEnd() {
        for ((alg, hash) in listOf(("MD5-sess" to false), ("SHA-256-sess" to false), ("SHA-256" to true), ("MD5-sess" to true), ("SHA-512-256" to true), ("SHA-512-256-sess" to false))) {
            DigestServer(alg, "auth", "Mufasa", "Circle of Life", userhash = hash).use { srv ->
                val col = buildCollection(tmp.resolve("c-$alg-$hash"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.Digest("Mufasa", "Circle of Life")), root = listOf(get("01", "/a"), get("02", "/b")))
                val report = runBlocking { Runner(engines()).run(Planner.plan(col), null) }
                assertEquals(listOf(200, 200), report.items.map { it.status }, "$alg userhash=$hash: ${report.items.mapNotNull { it.error }}")
                assertEquals(listOf("401", "200 00000001", "200 00000002"), srv.hits.toList(), "$alg userhash=$hash")
            }
        }
    }

    @Test fun digestAuthIntMd5StaleNonceAndWrongPassword() {
        DigestServer("MD5", "auth-int", "u", "pw").use { srv ->
            val col = buildCollection(
                tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.Digest("u", "pw")),
                root = listOf(get("01", "/a", http = HttpSpec("POST", "/a", body = Body.Form(listOf(KeyValue("k", "v w"))))), get("02", "/b")),
            )
            val runner = Runner(engines())
            val plan = Planner.plan(col)
            assertTrue(runBlocking { runner.run(plan, null) }.passed)
            assertEquals(listOf("401", "200 00000001", "200 00000002"), srv.hits.toList())
            assertEquals("k=v+w", srv.bodies.first()) // auth-int hashes exactly the bytes that were sent
            // the server rotates its nonce: the cached one is stale, answered once more with the new one
            srv.hits.clear(); srv.nonce = "nonce-2"; srv.staleNext = true
            assertTrue(runBlocking { runner.run(plan, null) }.passed)
            assertEquals(listOf("401", "200 00000001", "200 00000002"), srv.hits.toList())
        }
        DigestServer("MD5", "auth", "u", "right").use { srv ->
            val col = buildCollection(tmp.resolve("w"), CollectionConfig(name = "w", baseUrl = srv.base, auth = AuthSpec.Digest("u", "wrong")), root = listOf(get("01", "/a")))
            val item = runBlocking { Runner(engines()).run(Planner.plan(col), null) }.items.single()
            assertEquals(401, item.status) // answered once, then the 401 is the result: no retry loop
            assertEquals(listOf("401", "401"), srv.hits.toList())
        }
    }

    // ---- NTLM ---------------------------------------------------------------------------------------------

    /** Scripted NTLM server on a raw socket: the handshake is per connection, as with IIS. */
    private class NtlmServer(private val user: String, private val pass: String, private val domain: String) : AutoCloseable {
        private val ss = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        val base: String get() = "http://127.0.0.1:${ss.localPort}"
        /** "connection#: step" in arrival order. */
        val log = CopyOnWriteArrayList<String>()
        @Volatile var type3: ByteArray? = null
        private val serverChallenge = byteArrayOf(0x01, 0x23, 0x45, 0x67, 0x89.toByte(), 0xab.toByte(), 0xcd.toByte(), 0xef.toByte())
        // MS-NLMP 4.2.4.3 CHALLENGE_MESSAGE (server challenge 0123456789abcdef, target info Domain/Server)
        private val type2 = ("4e544c4d53535000020000000c000c003800000033828ae20123456789abcdef00000000000000002400240044000000060070170000000f" +
            "53006500720076006500720002000c0044006f006d00610069006e0001000c0053006500720076006500720000000000").chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        private var connections = 0
        private val thread = Thread {
            try { while (true) { val s = ss.accept(); val n = ++connections; Thread { s.use { serve(it, n) } }.apply { isDaemon = true }.start() } } catch (_: Exception) {}
        }.apply { isDaemon = true; start() }

        private fun serve(s: Socket, n: Int) {
            val input = s.getInputStream(); val out = s.getOutputStream()
            var authenticated = false
            while (true) {
                val head = ByteArrayOutputStream()
                while (true) {
                    val b = input.read(); if (b < 0) return
                    head.write(b)
                    val a = head.toByteArray(); val l = a.size
                    if (l >= 4 && a[l - 4] == '\r'.code.toByte() && a[l - 3] == '\n'.code.toByte() && a[l - 2] == '\r'.code.toByte() && a[l - 1] == '\n'.code.toByte()) break
                }
                val lines = head.toString(Charsets.ISO_8859_1).split("\r\n")
                val headers = lines.drop(1).filter { it.contains(':') }.associate { it.substringBefore(':').trim().lowercase() to it.substringAfter(':').trim() }
                headers["content-length"]?.toIntOrNull()?.let { input.readNBytes(it) }
                val token = headers["authorization"]?.takeIf { it.startsWith("NTLM ") }?.removePrefix("NTLM ")?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() }
                fun respond(status: String, extra: String = "", body: String = "") {
                    out.write("HTTP/1.1 $status\r\nContent-Length: ${body.length}\r\nConnection: keep-alive\r\n$extra\r\n$body".toByteArray(Charsets.ISO_8859_1)); out.flush()
                }
                when {
                    authenticated -> { log += "$n: ok"; respond("200 OK", body = "again") }
                    token == null -> { log += "$n: anonymous"; respond("401 Unauthorized", "WWW-Authenticate: Negotiate\r\nWWW-Authenticate: NTLM\r\n") }
                    token[8].toInt() == 1 -> { log += "$n: type1"; respond("401 Unauthorized", "WWW-Authenticate: NTLM ${Base64.getEncoder().encodeToString(type2)}\r\n") }
                    token[8].toInt() == 3 && verify(token) -> { log += "$n: type3"; type3 = token; authenticated = true; respond("200 OK", body = "hello") }
                    else -> { log += "$n: rejected"; respond("401 Unauthorized", "WWW-Authenticate: NTLM\r\n") }
                }
            }
        }

        private fun field(m: ByteArray, at: Int): ByteArray {
            val b = ByteBuffer.wrap(m).order(ByteOrder.LITTLE_ENDIAN)
            val len = b.getShort(at).toInt() and 0xffff; val off = b.getInt(at + 4)
            return m.copyOfRange(off, off + len)
        }

        /** Recomputes the NTLMv2 proof from the stored credentials, like a domain controller would. */
        private fun verify(t3: ByteArray): Boolean {
            val nt = field(t3, 20)
            if (nt.size < 16 || String(field(t3, 36), Charsets.UTF_16LE) != user || String(field(t3, 28), Charsets.UTF_16LE) != domain) return false
            val mac = Mac.getInstance("HmacMD5").apply { init(SecretKeySpec(Ntlm.ntowfv2(user, pass, domain), "HmacMD5")) }
            val expected = mac.doFinal(serverChallenge + nt.copyOfRange(16, nt.size))
            return expected.contentEquals(nt.copyOfRange(0, 16))
        }
        override fun close() { ss.close() }
    }

    @Test fun ntlmHandshakeRunsOnOneKeptAliveConnection() {
        NtlmServer("User", "Password", "Domain").use { srv ->
            val col = buildCollection(
                tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, auth = AuthSpec.Ntlm("{{user}}", "Password", "Domain", "WS01"), vars = listOf(KeyValue("user", "User"))),
                root = listOf(get("01", "/a", http = HttpSpec("POST", "/a", body = Body.Text("text/plain", "x")))),
            )
            val item = runBlocking { Runner(engines()).run(Planner.plan(col), null) }.items.single()
            assertEquals(200, item.status, item.error)
            assertEquals(listOf("1: type1", "1: type3"), srv.log.toList()) // both legs on connection 1
            val t3 = assertNotNull(srv.type3)
            assertTrue(String(t3, Charsets.ISO_8859_1).contains(String("WS01".toByteArray(Charsets.UTF_16LE), Charsets.ISO_8859_1)))
        }
        NtlmServer("User", "Password", "Domain").use { srv ->
            val col = buildCollection(tmp.resolve("w"), CollectionConfig(name = "w", baseUrl = srv.base, auth = AuthSpec.Ntlm("Domain\\User", "nope")), root = listOf(get("01", "/a")))
            val item = runBlocking { Runner(engines()).run(Planner.plan(col), null) }.items.single()
            assertEquals(401, item.status)
            assertEquals(listOf("1: type1", "1: rejected"), srv.log.toList())
        }
    }

    // ---- signing schemes: what is signed is what is sent ----------------------------------------------------

    private fun sha256Hex(b: ByteArray) = MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

    @Test fun sigV4OAuth1AndHawkSignTheBytesOnTheWire() {
        TestServer().use { srv ->
            val form = Body.Form(listOf(KeyValue("a", "1 2"), KeyValue("b", "é")))
            fun post(name: String, auth: AuthSpec, body: Body = form) = get(name, "/echo?q=1", http = HttpSpec("POST", "/echo?q=1", body = body)).copy(auth = auth)
            val col = buildCollection(
                tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("secret", "wJalrXUtnFEMI/K7MDENG+bPxRfiCYEXAMPLEKEY"))),
                root = listOf(
                    post("01 aws header", AuthSpec.AwsV4("AKIDEXAMPLE", "{{secret}}", sessionToken = "sess", region = "eu-west-1", service = "s3")),
                    post("02 aws query", AuthSpec.AwsV4("AKIDEXAMPLE", "{{secret}}", service = "execute-api", placement = "query", expiresSeconds = 60)),
                    post("03 oauth1 body", AuthSpec.OAuth1("ck", "cs", "tok", "ts", placement = "body", timestamp = "1", nonce = "n")),
                    post("04 oauth1 header", AuthSpec.OAuth1("ck", "cs", signatureMethod = "HMAC-SHA256")),
                    post("05 hawk", AuthSpec.Hawk("id1", "key1", includePayloadHash = true), Body.Text("text/plain", "Thank you for flying Hawk")),
                    post("06 aws multipart", AuthSpec.AwsV4("AKIDEXAMPLE", "{{secret}}", service = "s3"), Body.Multipart(listOf(lh.model.MultipartPart("f", "v")))),
                ),
            )
            val logs = mutableListOf<String>()
            val report = runBlocking { Runner(engines()).run(Planner.plan(col), null) { e -> if (e is RunEvent.Exec && e.event is ExecEvent.Log) logs += (e.event as ExecEvent.Log).text } }
            assertTrue(report.passed, report.items.mapNotNull { it.error }.toString())
            val seen = srv.seen.toList()
            assertEquals(6, seen.size)
            val aws = seen[0]; val awsQ = seen[1]; val o1b = seen[2]; val o1h = seen[3]; val hawk = seen[4]; val awsM = seen[5]

            assertEquals("a=1+2&b=%C3%A9", aws.body)
            assertEquals(sha256Hex(aws.body.toByteArray()), aws.headers["x-amz-content-sha256"])
            assertEquals("sess", aws.headers["x-amz-security-token"])
            assertTrue(aws.headers.getValue("authorization").startsWith("AWS4-HMAC-SHA256 Credential=AKIDEXAMPLE/"), aws.headers["authorization"])
            assertTrue(aws.headers.getValue("authorization").contains("/eu-west-1/s3/aws4_request"))

            assertFalse("authorization" in awsQ.headers)
            assertTrue(awsQ.query!!.startsWith("q=1&X-Amz-Algorithm=AWS4-HMAC-SHA256&X-Amz-Credential=AKIDEXAMPLE%2F"), awsQ.query)
            assertTrue(awsQ.query.contains("X-Amz-Expires=60") && Regex("X-Amz-Signature=[0-9a-f]{64}$").containsMatchIn(awsQ.query), awsQ.query)

            // OAuth 1.0 body placement: recompute the signature over what the server received
            val sent = lh.auth.Form.decode(o1b.body)
            val check = AuthRequest("POST", "${srv.base}/echo?q=1", mutableListOf("Content-Type" to "application/x-www-form-urlencoded"), "a=1+2&b=%C3%A9".toByteArray())
            val oauthParams = sent.filter { it.first.startsWith("oauth_") && it.first != "oauth_signature" }
            val expected = lh.auth.OAuth1.signature(lh.auth.OAuth1.Params("ck", "cs", "tok", "ts"), lh.auth.OAuth1.baseString(check, oauthParams))
            assertEquals(expected, sent.first { it.first == "oauth_signature" }.second)
            assertEquals(listOf("a" to "1 2", "b" to "é"), sent.take(2))
            assertTrue(o1b.headers["content-type"]!!.startsWith("application/x-www-form-urlencoded"), o1b.headers["content-type"])

            assertTrue(o1h.headers.getValue("authorization").startsWith("OAuth oauth_consumer_key=\"ck\", oauth_signature_method=\"HMAC-SHA256\""), o1h.headers["authorization"])

            val h = hawk.headers.getValue("authorization")
            assertTrue(h.contains("hash=\"${Hawk.payloadHash("sha256", hawk.headers["content-type"], hawk.body.toByteArray())}\""), h)
            assertEquals("Yi9LfIIFRtBEPt74PVmbTF/xVAwPn7ub15ePICfgnuY=", Hawk.payloadHash("sha256", hawk.headers["content-type"], hawk.body.toByteArray()))

            assertEquals("UNSIGNED-PAYLOAD", awsM.headers["x-amz-content-sha256"])
            assertTrue(logs.any { it.contains("UNSIGNED-PAYLOAD") }, logs.toString())
            assertTrue(logs.none { it.contains("wJalrXUtnFEMI") }, "secret key must not be logged")
        }
    }

    @Test fun challengeSchemesOnNonHttpProtocolsAreReportedNotSilentlyDropped() {
        val r = AuthRequest("GET", "ws://127.0.0.1:1/x")
        val note = AuthSchemes.apply(AuthSpec.Ntlm("u", "p"), r, { it }, AuthSchemes.Context(challengeCapable = false))
        assertTrue(note!!.contains("NTLM")); assertEquals(null, r.header("Authorization"))
        assertTrue(AuthSchemes.apply(AuthSpec.Digest("u", "p"), r, { it }, AuthSchemes.Context(challengeCapable = false))!!.contains("Digest"))
        assertEquals(listOf("Digest realm=\"a, b\", nonce=\"n\"", "Basic realm=\"x\"", "NTLM", "Negotiate abc="),
            AuthSchemes.splitChallenges("Digest realm=\"a, b\", nonce=\"n\", Basic realm=\"x\", NTLM, Negotiate abc="))
    }

    // ---- OAuth 2.0 client authentication with JWT assertions, against the mock IdP --------------------------

    private fun pem(der: ByteArray) = "-----BEGIN PRIVATE KEY-----\n" + Base64.getMimeEncoder(64, "\n".toByteArray()).encodeToString(der) + "\n-----END PRIVATE KEY-----\n"

    @Test fun privateKeyJwtAndClientSecretJwtAuthenticateAtTheMockIdp() {
        val rsa = RSAKeyGenerator(2048).keyID("rsa-1").generate()
        val ec = ECKeyGenerator(Curve.P_256).keyID("ec-1").generate()
        val idp = MockIdp.start(IdpConfig(clients = listOf(
            IdpClient("rsa-client", authMethod = ClientAuth.PRIVATE_KEY_JWT, publicJwk = rsa.toPublicJWK().toJSONString()),
            IdpClient("ec-client", authMethod = ClientAuth.PRIVATE_KEY_JWT, publicJwk = ec.toPublicJWK().toJSONString()),
            IdpClient("hs-client", secret = "short-secret", authMethod = ClientAuth.SECRET_JWT),
        )))
        try {
            TestServer().use { srv ->
                val engines = engines()
                fun cfg(vararg kv: Pair<String, String>) = AuthSpec.OAuth2(mapOf("grant_type" to "client_credentials", "access_token_url" to idp.endpoints.token) + kv)
                fun req(name: String, auth: AuthSpec) = get(name, "/echo").copy(auth = auth)
                val col = buildCollection(
                    tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base, vars = listOf(KeyValue("rsaKey", pem(rsa.toPrivateKey().encoded)))),
                    root = listOf(
                        req("01 rsa pem", cfg("client_id" to "rsa-client", "client_auth_method" to "private_key_jwt", "private_key" to "{{rsaKey}}", "client_assertion_kid" to "rsa-1")),
                        req("02 rsa jwk ps256", cfg("client_id" to "rsa-client", "client_auth_method" to "private_key_jwt", "private_key" to rsa.toJSONString(), "client_assertion_alg" to "PS256", "id" to "ps")),
                        req("03 ec pem", cfg("client_id" to "ec-client", "client_auth_method" to "private_key_jwt", "private_key" to pem(ec.toECPrivateKey().encoded))),
                        req("04 hs256", cfg("client_id" to "hs-client", "client_secret" to "short-secret", "client_auth_method" to "client_secret_jwt")),
                        req("05 wrong key", cfg("client_id" to "rsa-client", "client_auth_method" to "private_key_jwt", "private_key" to pem(ec.toECPrivateKey().encoded), "id" to "bad")),
                        req("06 no key", cfg("client_id" to "rsa-client", "client_auth_method" to "private_key_jwt", "id" to "nokey")),
                    ),
                )
                val oauth = OAuthRuntime(EngineTokenHttp(engines.getValue("http")), "c")
                val report = runBlocking { Runner(engines, auth = AuthApplier(oauth)).run(Planner.plan(col), null, RunOptions(bail = false)) }
                val byName = report.items.associateBy { it.name }
                for (ok in listOf("01 rsa pem", "02 rsa jwk ps256", "03 ec pem", "04 hs256")) assertEquals(200, byName.getValue(ok).status, "$ok: ${byName.getValue(ok).error}")
                assertEquals(4, srv.seen.size)
                assertTrue(srv.seen.all { it.headers.getValue("authorization").startsWith("Bearer ") && it.headers.getValue("authorization").length > 20 })
                assertTrue(byName.getValue("05 wrong key").error!!.startsWith("auth failed"), byName.getValue("05 wrong key").error)
                assertTrue(byName.getValue("06 no key").error!!.contains("private_key"), byName.getValue("06 no key").error)
                assertTrue(report.items.none { (it.error.orEmpty() + it.logs.joinToString()).contains("BEGIN PRIVATE KEY") })
            }
        } finally { idp.close() }
    }
}
