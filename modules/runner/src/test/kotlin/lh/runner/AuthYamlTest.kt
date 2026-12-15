package lh.runner

import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.LhYaml
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertEquals

class AuthYamlTest {
    private val all = listOf(
        AuthSpec.Digest("ada", "{{pw}}"),
        AuthSpec.AwsV4("{{awsKey}}", "{{awsSecret}}", region = "eu-west-1", service = "s3", placement = "query", expiresSeconds = 300),
        AuthSpec.OAuth1("ck", "{{cs}}", "tok", "{{ts}}", "HMAC-SHA256"),
        AuthSpec.Ntlm("ada", "{{pw}}", "CORP"),
        AuthSpec.Hawk("dh37fgj492je", "{{hawkKey}}", includePayloadHash = true),
        AuthSpec.EdgeGrid("akab-c", "{{egSecret}}", "akab-a", "X-Test1,X-Test2", 2048),
        AuthSpec.Asap("issuer/app", "svc", "issuer/key-1", "{{asapKey}}", "ES256", "sub", 600),
        AuthSpec.AwsV4("ak", "{{sk}}", algorithm = "AWS4-ECDSA-P256-SHA256", regionSet = "us-east-1,eu-west-1", signAllHeaders = true),
        AuthSpec.OAuth1("ck", "{{cs}}", requestTokenUrl = "https://p/rt", authorizeUrl = "https://p/auth", accessTokenUrl = "https://p/at", callback = "oob"),
    )

    @Test fun everySchemeRoundTripsThroughTheCollectionYaml(): Unit {
        for (a in all) {
            val r = Request(name = "r", auth = a, http = HttpSpec("GET", "https://x.test"))
            val yaml = LhYaml.encode(Request.serializer(), r)
            assertEquals(r, LhYaml.decode(Request.serializer(), yaml))
        }
        // files written before a field existed keep loading: every field but the credentials has a default
        val minimal = LhYaml.decode(Request.serializer(), "name: r\nauth:\n  type: awsv4\n  accessKey: A\n  secretKey: S\n")
        assertEquals(AuthSpec.AwsV4("A", "S"), minimal.auth)
        assertEquals(AuthSpec.OAuth1("ck"), LhYaml.decode(Request.serializer(), "name: r\nauth:\n  type: oauth1\n  consumerKey: ck\n").auth)
    }
}
