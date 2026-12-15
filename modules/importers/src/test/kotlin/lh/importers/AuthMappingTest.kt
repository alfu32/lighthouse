package lh.importers

import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.Request
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuthMappingTest {
    @TempDir lateinit var tmp: Path

    private val all = listOf(
        AuthSpec.Digest("ada", "{{pw}}"),
        AuthSpec.AwsV4("AKID", "sec", "tok", "eu-west-1", "s3", "query"),
        AuthSpec.AwsV4("AKID", "sec", service = "execute-api"),
        AuthSpec.OAuth1("ck", "cs", "tok", "ts", "HMAC-SHA256", realm = "r", includeBodyHash = true),
        AuthSpec.OAuth1("ck", signatureMethod = "RSA-SHA1", privateKey = "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----", placement = "query"),
        AuthSpec.Ntlm("ada", "pw", "CORP", "WS1"),
        AuthSpec.Hawk("id1", "key1", "sha1", ext = "e", app = "a", dlg = "d", includePayloadHash = true),
        AuthSpec.EdgeGrid("ct", "cs", "at", "X-A,X-B"),
        AuthSpec.Asap("iss/app", "svc", "iss/k1", "-----BEGIN PRIVATE KEY-----\nAAAA\n-----END PRIVATE KEY-----", "ES256", "sub", 600),
    )
    private fun collection(auths: List<AuthSpec>) = ImportedCollection("c", ImportedFolder("c", items = auths.mapIndexed { i, a ->
        ImportedRequest(Request(name = "r$i", auth = a, http = HttpSpec("GET", "https://x.test/$i")))
    }))
    private fun auths(c: ImportedCollection?) = c!!.root.items.map { (it as ImportedRequest).request.auth }

    @Test fun `postman round trips every scheme`() {
        val exported = PostmanExporter.export(collection(all))
        assertTrue(exported.diagnostics.isEmpty(), exported.diagnostics.toString())
        val back = PostmanCollectionImporter.importText(exported.text, "re.json")
        assertEquals(all, auths(back.collection))
        // the one lossy case is reported on import
        assertTrue(back.diagnostics.any { it.message.contains("OAuth 1.0") && it.message.contains("query placement") }, back.diagnostics.toString())
    }

    @Test fun `postman native fields are mapped`() {
        val json = """{"info":{"name":"n","schema":"https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},"item":[
          {"name":"a","request":{"method":"GET","url":"https://x.test","auth":{"type":"hawk","hawk":[{"key":"authId","value":"i"},{"key":"authKey","value":"k"},{"key":"extraData","value":"x"},{"key":"includePayloadHash","value":true,"type":"boolean"}]}}},
          {"name":"b","request":{"method":"GET","url":"https://x.test","auth":{"type":"awsv4","awsv4":[{"key":"accessKey","value":"A"},{"key":"secretKey","value":"S"},{"key":"service","value":"s3"},{"key":"addAuthDataToQuery","value":true}]}}},
          {"name":"c","request":{"method":"GET","url":"https://x.test","auth":{"type":"mystery","mystery":[]}}}]}"""
        val r = PostmanCollectionImporter.importText(json, "x.json")
        assertEquals(listOf(AuthSpec.Hawk("i", "k", ext = "x", includePayloadHash = true), AuthSpec.AwsV4("A", "S", service = "s3", placement = "query"), AuthSpec.Inherit), auths(r.collection))
        assertTrue(r.diagnostics.any { it.message.contains("'mystery' is not supported") })
    }

    @Test fun `insomnia iam oauth1 ntlm digest and hawk`() {
        fun req(id: String, auth: String) = """{"_id":"$id","_type":"request","parentId":"wrk_1","name":"$id","method":"GET","url":"https://x.test","authentication":$auth}"""
        val json = """{"_type":"export","__export_format":4,"resources":[{"_id":"wrk_1","_type":"workspace","name":"W"},
          ${req("req_1", """{"type":"iam","accessKeyId":"A","secretAccessKey":"S","sessionToken":"T","region":"eu-west-1","service":"s3"}""")},
          ${req("req_2", """{"type":"oauth1","consumerKey":"ck","consumerSecret":"cs","tokenKey":"t","tokenSecret":"ts","signatureMethod":"HMAC-SHA256","version":"1.0"}""")},
          ${req("req_3", """{"type":"ntlm","username":"u","password":"p"}""")},
          ${req("req_4", """{"type":"digest","username":"u","password":"p"}""")},
          ${req("req_5", """{"type":"hawk","id":"i","key":"k","algorithm":"sha1","validatePayload":true}""")},
          ${req("req_6", """{"type":"mystery","issuer":"x"}""")}]}"""
        val r = InsomniaImporter.importText(json, "x.json")
        assertEquals(
            setOf(
                AuthSpec.AwsV4("A", "S", "T", "eu-west-1", "s3"), AuthSpec.OAuth1("ck", "cs", "t", "ts", "HMAC-SHA256"), AuthSpec.Ntlm("u", "p"),
                AuthSpec.Digest("u", "p"), AuthSpec.Hawk("i", "k", "sha1", includePayloadHash = true), AuthSpec.Inherit,
            ),
            auths(r.collection).toSet(),
        )
        assertTrue(r.diagnostics.any { it.message.contains("'mystery' is not supported") })
    }

    @Test fun `bruno round trips what it has and reports what it lacks`() {
        val native = listOf(AuthSpec.Digest("ada", "pw"), AuthSpec.Ntlm("ada", "pw", "CORP"), AuthSpec.AwsV4("AKID", "sec", "tok", "eu-west-1", "s3"))
        val dir = tmp.resolve("b")
        val diags = BrunoExporter.write(collection(native + AuthSpec.OAuth1("ck", "cs") + AuthSpec.Hawk("i", "k")), emptyList(), dir)
        assertEquals(listOf("OAuth 1.0 authentication has no Bruno equivalent; exported as 'inherit'", "Hawk authentication has no Bruno equivalent; exported as 'inherit'"), diags.map { it.message })
        val back = BrunoImporter.import(dir)
        assertTrue(back.diagnostics.none { it.severity != Severity.INFO }, back.diagnostics.toString())
        assertEquals(native + AuthSpec.Inherit + AuthSpec.Inherit, auths(back.collection))
    }

    @Test fun `curl digest ntlm and sigv4 both ways`() {
        val expressible = listOf(AuthSpec.Digest("ada", "p w"), AuthSpec.Ntlm("ada", "pw", "CORP"), AuthSpec.Ntlm("ada", "pw"), AuthSpec.AwsV4("AKID", "sec", region = "eu-west-1", service = "s3"))
        for (a in expressible) {
            val text = CurlExporter.export(Request(name = "r", auth = a, http = HttpSpec("GET", "https://x.test/a"))).text
            assertEquals(a, auths(CurlImporter.importText(text, "c.txt").collection).single(), text)
        }
        val imported = CurlImporter.importText("curl --aws-sigv4 'aws:amz:us-west-2:execute-api' -u 'K:S' https://x.test/\ncurl --negotiate -u : https://x.test/", "c.txt")
        assertEquals(listOf(AuthSpec.AwsV4("K", "S", region = "us-west-2", service = "execute-api"), AuthSpec.Inherit), auths(imported.collection))
        assertTrue(imported.diagnostics.any { it.message.contains("--negotiate") })
        for (a in listOf(AuthSpec.OAuth1("ck", "cs"), AuthSpec.Hawk("i", "k"))) {
            val e = CurlExporter.export(Request(name = "r", auth = a, http = HttpSpec("GET", "https://x.test/a")))
            assertTrue(e.diagnostics.single().message.contains("cannot be expressed as a curl option"), e.diagnostics.toString())
        }
    }

    @Test fun `postman edgegrid and asap and insomnia asap are imported`() {
        val json = """{"info":{"name":"n","schema":"https://schema.getpostman.com/json/collection/v2.1.0/collection.json"},"item":[
          {"name":"a","request":{"method":"GET","url":"https://x.test","auth":{"type":"edgegrid","edgegrid":[{"key":"clientToken","value":"ct"},{"key":"clientSecret","value":"cs"},{"key":"accessToken","value":"at"},{"key":"headersToSign","value":"X-A"},{"key":"baseURi","value":"https://b"}]}}},
          {"name":"b","request":{"method":"GET","url":"https://x.test","auth":{"type":"asap","asap":[{"key":"issuer","value":"i"},{"key":"audience","value":"a"},{"key":"kid","value":"k"},{"key":"privateKey","value":"P"},{"key":"algorithm","value":"RS256"},{"key":"expiry","value":"120"}]}}}]}"""
        val r = PostmanCollectionImporter.importText(json, "x.json")
        assertEquals(listOf(AuthSpec.EdgeGrid("ct", "cs", "at", "X-A"), AuthSpec.Asap("i", "a", "k", "P", "RS256", lifetimeSeconds = 120)), auths(r.collection))
        val ins = """{"_type":"export","__export_format":4,"resources":[{"_id":"wrk_1","_type":"workspace","name":"W"},
          {"_id":"r1","_type":"request","parentId":"wrk_1","name":"r1","method":"GET","url":"https://x.test","authentication":{"type":"asap","issuer":"i","subject":"s","audience":"a","keyId":"k","privateKey":"P","additionalClaims":"{}"}}]}"""
        assertEquals(listOf(AuthSpec.Asap("i", "a", "k", "P", "RS256", "s")), auths(InsomniaImporter.importText(ins, "i.json").collection))
    }
}
