package lh.runner

import kotlinx.coroutines.runBlocking
import lh.auth.InMemoryTokenStore
import lh.auth.OAuth1
import lh.auth.OAuth1Config
import lh.auth.TokenKey
import lh.auth.TokenSet
import lh.auth.AuthRequest
import lh.http.HttpEngineConfig
import lh.model.AuthSpec
import lh.storage.CollectionConfig
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuthNewSchemesRunTest {
    @TempDir lateinit var tmp: Path
    private fun engines() = Engines.default(HttpEngineConfig(cookieStore = null))

    @Test fun `edgegrid, ASAP and SigV4A requests carry their credentials on the wire`(): Unit {
        val rsa = com.nimbusds.jose.jwk.gen.RSAKeyGenerator(2048).generate()
        val pem = "-----BEGIN PRIVATE KEY-----\n" + java.util.Base64.getMimeEncoder().encodeToString(rsa.toPrivateKey().encoded) + "\n-----END PRIVATE KEY-----"
        TestServer().use { srv ->
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(
                get("01 edge", "/echo").copy(auth = AuthSpec.EdgeGrid("ct", "cs", "at", "X-Custom")),
                get("02 asap", "/echo").copy(auth = AuthSpec.Asap("iss/app", "svc", "iss/k1", pem, "PS256")),
                get("03 v4a", "/echo").copy(auth = AuthSpec.AwsV4("AKID", "secret", service = "execute-api", algorithm = "AWS4-ECDSA-P256-SHA256", regionSet = "us-east-1,eu-west-1", signAllHeaders = true)),
            ))
            val report = runBlocking { Runner(engines()).run(Planner.plan(col), null, RunOptions(bail = false)) }
            report.items.forEach { assertEquals(200, it.status, "${it.name}: ${it.error}") }
            val seen = srv.seen.associateBy { it.headers.getValue("authorization").substringBefore(' ') }
            assertTrue(seen.getValue("EG1-HMAC-SHA256").headers.getValue("authorization").contains("client_token=ct;access_token=at;timestamp="))
            val jwt = com.nimbusds.jose.JWSObject.parse(seen.getValue("Bearer").headers.getValue("authorization").removePrefix("Bearer "))
            assertEquals("iss/k1", jwt.header.keyID); assertTrue(jwt.verify(com.nimbusds.jose.crypto.RSASSAVerifier(rsa.toRSAPublicKey())))
            val a = seen.getValue("AWS4-ECDSA-P256-SHA256")
            assertEquals("us-east-1,eu-west-1", a.headers["x-amz-region-set"])
            assertTrue(a.headers.getValue("authorization").contains("Credential=AKID/"), a.headers.getValue("authorization"))
        }
    }

    @Test fun `OAuth1 uses the stored three-legged token and signs with its secret`(): Unit {
        TestServer().use { srv ->
            val spec = AuthSpec.OAuth1("ck", "cs", signatureMethod = "HMAC-SHA1", timestamp = "1", nonce = "n",
                requestTokenUrl = "${srv.base}/rt", authorizeUrl = "${srv.base}/auth", accessTokenUrl = "${srv.base}/at")
            val store = InMemoryTokenStore()
            runBlocking { store.put(TokenKey("c", OAuth1Config("ck", accessTokenUrl = spec.accessTokenUrl, requestTokenUrl = "", authorizeUrl = "").id), TokenSet("acc-token", tokenType = "OAuth", tokenSecret = "acc-secret")) }
            val oauth = OAuthRuntime(EngineTokenHttp(engines().getValue("http")), "c", store)
            val col = buildCollection(tmp.resolve("c"), CollectionConfig(name = "c", baseUrl = srv.base), root = listOf(get("01", "/echo?x=1").copy(auth = spec)))
            val report = runBlocking { Runner(engines(), auth = AuthApplier(oauth)).run(Planner.plan(col), null, RunOptions(bail = false)) }
            assertEquals(200, report.items.single().status, report.items.single().error)
            val sent = srv.seen.single().headers.getValue("authorization")
            val expected = AuthRequest("GET", "${srv.base}/echo?x=1").also { OAuth1.apply(it, OAuth1.Params("ck", "cs", "acc-token", "acc-secret", timestamp = "1", nonce = "n")) }.header("Authorization")
            assertEquals(expected, sent)
            assertTrue(sent.contains("oauth_token=\"acc-token\""))
        }
    }
}
