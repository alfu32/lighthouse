package lh.codegen

import lh.model.AuthSpec
import lh.model.HttpSpec
import lh.model.Request
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AuthSnippetsTest {
    private val snippets = Snippets()
    private fun req(auth: AuthSpec) = Request(name = "r", auth = auth, http = HttpSpec("GET", "https://api.example.com/x"))
    private val secrets = SnippetOptions(includeSecrets = true)

    @Test fun curlUsesItsNativeOptionsForDigestNtlmAndSigV4(): Unit {
        assertContains(snippets.render(req(AuthSpec.Digest("ada", "it's")), "curl", secrets), "  --digest --user 'ada:it'\\''s' \\\n")
        assertContains(snippets.render(req(AuthSpec.Ntlm("ada", "pw", "CORP")), "curl", secrets), "  --ntlm --user 'CORP\\ada:pw' \\\n")
        val aws = snippets.render(req(AuthSpec.AwsV4("AKID", "{{awsSecret}}", sessionToken = "tok", region = "eu-west-1", service = "s3", unsignedPayload = true)), "curl", secrets)
        assertContains(aws, "  --aws-sigv4 'aws:amz:eu-west-1:s3' --user 'AKID:{{awsSecret}}' \\\n")
        assertContains(aws, "--header 'X-Amz-Security-Token: tok'"); assertContains(aws, "--header 'X-Amz-Content-Sha256: UNSIGNED-PAYLOAD'")
        // typed-in credentials are hidden unless secrets are included
        val hidden = snippets.render(req(AuthSpec.Digest("ada", "pw")), "curl")
        assertContains(hidden, "--digest --user '<username>:<password>'"); assertFalse(hidden.contains("pw'"))
        assertTrue(snippets.render(req(AuthSpec.AwsV4("a", "b", service = "s3", placement = "query")), "curl", secrets).startsWith("# AWS Signature v4 query"))
    }

    @Test fun signatureSchemesBecomeACommentInEveryTarget(): Unit {
        for (auth in listOf(AuthSpec.OAuth1("ck", "cs"), AuthSpec.Hawk("id1", "k"), AuthSpec.Digest("u", "p"), AuthSpec.Ntlm("u", "p"), AuthSpec.AwsV4("a", "b", service = "s3"))) {
            for (t in snippets.targets()) {
                val text = try { snippets.render(req(auth), t.id, secrets) } catch (e: GenerationException) { continue } // protocol-specific targets (grpcurl, websocat) do not apply to HTTP
                val word = when (auth) { is AuthSpec.OAuth1 -> "OAuth 1.0a"; is AuthSpec.Hawk -> "Hawk"; is AuthSpec.Digest -> "Digest"; is AuthSpec.Ntlm -> "NTLM"; else -> "AWS Signature v4" }
                val kind = when (auth) { is AuthSpec.Digest -> "digest"; is AuthSpec.Ntlm -> "ntlm"; is AuthSpec.AwsV4 -> "aws"; is AuthSpec.Hawk -> "hawk"; else -> "" }
                val expressed = (t.id == "curl" && (auth is AuthSpec.Digest || auth is AuthSpec.Ntlm || auth is AuthSpec.AwsV4)) || kind in Snippets.NATIVE_AUTH[t.id].orEmpty()
                if (expressed) assertFalse(text.lines().first().contains(word), "${t.id}: $text")
                else assertTrue(text.lines().take(2).any { Regex("^(#|//|/\\*|--|;|%|REM )").containsMatchIn(it) && (it.contains(word) || it.contains("Authentication:")) }, "${t.id} $word:\n$text")
                assertFalse(text.contains("cs&") || text.contains("consumerSecret"), t.id)
            }
        }
    }

    @Test fun targetsWithNativeSupportEmitWorkingCodeAndNoCommentForTheScheme(): Unit {
        val digest = req(AuthSpec.Digest("ada", "pw"))
        assertContains(snippets.render(digest, "python-requests", secrets), "auth=HTTPDigestAuth(\"ada\", \"pw\"),")
        assertContains(snippets.render(digest, "python-requests", secrets), "from requests.auth import HTTPDigestAuth")
        assertContains(snippets.render(digest, "python-httpx", secrets), "auth=httpx.DigestAuth(\"ada\", \"pw\"),")
        assertContains(snippets.render(digest, "go-resty", secrets), "client.SetDigestAuth(\"ada\", \"pw\")")
        assertContains(snippets.render(digest, "php-guzzle", secrets), "'auth' => ['ada', 'pw', 'digest'],")
        assertContains(snippets.render(digest, "c-libcurl", secrets), "CURLOPT_HTTPAUTH, CURLAUTH_DIGEST")
        val apache = snippets.render(digest, "java-apache-httpclient5", secrets)
        assertContains(apache, "setDefaultCredentialsProvider(credentials)"); assertContains(apache, "new UsernamePasswordCredentials(\"ada\", \"pw\".toCharArray())")
        assertFalse(snippets.render(digest, "python-requests", secrets).contains("Digest authentication"))
        // credentials typed in are hidden without includeSecrets
        assertContains(snippets.render(digest, "python-requests"), "HTTPDigestAuth(\"<username>\", \"<password>\")")
        // targets without library support keep the comment
        assertContains(snippets.render(digest, "javascript-axios", secrets).lines().first(), "Digest")

        val ntlm = snippets.render(req(AuthSpec.Ntlm("ada", "pw", "CORP")), "python-requests", secrets)
        assertContains(ntlm, "HttpNtlmAuth(\"CORP\\\\ada\", \"pw\")")
        assertContains(snippets.render(req(AuthSpec.Ntlm("ada", "pw", "CORP")), "c-libcurl", secrets), "CURLAUTH_NTLM")

        val aws = req(AuthSpec.AwsV4("AKID", "SECRET", sessionToken = "TOK", region = "eu-west-1", service = "s3"))
        assertContains(snippets.render(aws, "python-requests", secrets), "auth=AWS4Auth(\"AKID\", \"SECRET\", \"eu-west-1\", \"s3\", session_token=\"TOK\"),")
        val awsC = snippets.render(aws, "c-libcurl", secrets)
        assertContains(awsC, "CURLOPT_AWS_SIGV4, \"aws:amz:eu-west-1:s3\""); assertContains(awsC, "X-Amz-Security-Token: TOK")
        // SigV4A and presigned URLs have no library support in these targets: comment stays
        assertTrue(snippets.render(req(AuthSpec.AwsV4("a", "b", service = "s3", algorithm = "AWS4-ECDSA-P256-SHA256", regionSet = "*")), "python-requests", secrets).startsWith("# AWS Signature v4"))
        assertTrue(snippets.render(req(AuthSpec.AwsV4("a", "b", service = "s3", placement = "query")), "python-requests", secrets).startsWith("# AWS Signature v4"))

        val o1 = snippets.render(req(AuthSpec.OAuth1("ck", "cs", "tok", "ts")), "python-requests", secrets)
        assertContains(o1, "auth=OAuth1(\"ck\", \"cs\", \"tok\", \"ts\"),"); assertContains(o1, "from requests_oauthlib import OAuth1")
        assertContains(snippets.render(req(AuthSpec.Hawk("id1", "k1")), "python-requests", secrets), "auth=HawkAuth(id=\"id1\", key=\"k1\", algorithm=\"sha256\"),")
        // RSA-SHA1 and query placement: not expressed through the library, comment stays
        assertTrue(snippets.render(req(AuthSpec.OAuth1("ck", "cs", "t", "s", signatureMethod = "RSA-SHA1")), "python-requests", secrets).startsWith("# OAuth 1.0a"))
    }
}
